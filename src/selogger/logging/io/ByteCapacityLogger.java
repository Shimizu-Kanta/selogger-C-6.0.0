package selogger.logging.io;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;

import selogger.logging.IErrorLogger;
import selogger.logging.IEventLogger;
import selogger.logging.io.ByteCapacityBuffer.JsonOut;
import selogger.logging.io.ByteCapacityObjects.Entry;
import selogger.logging.io.ProposedMethodLogger.PrometObjectRecordingStrategy;
import selogger.logging.util.ObjectIdMap;
import selogger.logging.util.ThreadId;
import selogger.logging.util.Utf8Json;
import selogger.weaver.DataInfo;
import selogger.weaver.IDataInfoListener;
import selogger.weaver.method.InstructionAttributes.AttrProc;
import selogger.weaver.method.OpcodesUtil;

/**
 * 容量制御モード（format=prometbyte）のロガー。出力 JSON ファイルのサイズを指定容量 B バイト以下に保つ。
 *
 * <p>promet（{@link ProposedMethodLogger}）とは別のクラスで、promet の挙動と出力には影響しない。</p>
 *
 * <h2>使用量の追跡</h2>
 * 使用量を「固定費」「record」「objects」に分け、書き出すときと同じ UTF-8 バイト数で数える。
 * <ul>
 * <li>固定費：ファイル先頭・末尾と各一覧の構文、methods の各行（methods 圧縮 ON 時）、
 *     各イベント種類の行の record 以外（メタデータ、freq / record 欄、value / seqnum / thread の配列の構文）。
 *     freq と record の桁数は値の変化に合わせて正確に追跡する。</li>
 * <li>record：各イベントの value・seqnum・thread の1件分（区切りのカンマ3つを含む）。</li>
 * <li>objects：objects 一覧の各行（objects 圧縮 ON 時のみ）。</li>
 * </ul>
 *
 * <h2>削減</h2>
 * イベントを1件記録するたびに使用量を確認し、B を超えていたら削減する。
 * <ol>
 * <li>record と objects に使える予算を r ×（B − 固定費）とする（r は leaverate）。</li>
 * <li>全イベント種類に共通の「最新側からの累積バイト数の上限 c」を、
 *     Σ_i kept_i(c) + objects(c) ≦ 予算 を満たす最大の値として二分探索で求める。
 *     objects(c) は、残すイベントから参照されるオブジェクトの行の合計。</li>
 * <li>最新1件保持（keeplatest）：全種類の最新1件（とその参照オブジェクト）が予算に収まるときだけ、
 *     各種類で max（c で残せる件数, 1）件を残す。収まらなければ c だけで制御する。削減のたびに判定する。</li>
 * <li>各種類で古いイベントから捨て、参照カウントが 0 になったオブジェクトを objects から外す。</li>
 * </ol>
 * 固定費だけで B を超えた場合は警告を1回出し、record をすべて捨て、以降は freq だけを数える
 * （出力は B を超える。手法の制約として扱う）。
 *
 * <h2>出力形式</h2>
 * <pre>
 * { "format":"promet-byte", "version":3, "capacity":B, "compress":{"methods":true,"objects":true},
 * "methods": [
 * {"id":0,"loadedFrom":...,"filename":...,"cname":...,"mname":...,"mdesc":...,"mhash":...},
 * ...
 * ],
 * "objects": [
 * {"id":1,"type":"java.lang.String","str":"abc"},
 * ...
 * ],
 * "events": [
 * {"m":0,"line":..,"inst":..,"event":..,"attr":{..},"valuetype":..,"freq":..,"record":..,"value":[..],"seqnum":[..],"thread":[..]},
 * ...
 * ]}
 * </pre>
 * methods 圧縮 OFF なら methods 一覧を書かず、各イベント種類の行にメソッド情報を書く（promet と同じ）。
 * objects 圧縮 OFF なら objects 一覧を書かず、value にオブジェクトの id・型名・文字列をインラインで書く（promet と同じ）。
 * 一覧は常に methods → objects → events の順。HTML 向けエスケープはせず、非ASCII文字は UTF-8 のまま書く。
 */
public class ByteCapacityLogger implements IEventLogger, IDataInfoListener {

	public static final String FORMAT_NAME = "promet-byte";
	public static final int FORMAT_VERSION = 3;

	static final String METHODS_OPEN = ",\n\"methods\": [\n";
	static final String OBJECTS_OPEN = ",\n\"objects\": [\n";
	static final String EVENTS_OPEN = ",\n\"events\": [\n";
	static final String LIST_CLOSE = "\n]";
	static final String FILE_CLOSE = "}";
	static final String ITEM_SEPARATOR = ",\n";
	static final int SEPARATOR_BYTES = ByteCapacityObjects.SEPARATOR_BYTES;

	static final String FREQ_KEY = ",\"freq\":";
	static final String RECORD_KEY = ",\"record\":";
	static final String VALUE_OPEN = ",\"value\":[";
	static final String SEQNUM_OPEN = ",\"seqnum\":[";
	static final String THREAD_OPEN = ",\"thread\":[";
	static final String ARRAY_CLOSE = "]";
	static final String KIND_CLOSE = "}";

	/** 1件のイベントに数える区切り（value・seqnum・thread の各配列のカンマ） */
	static final int EVENT_SEPARATOR_BYTES = 3;

	/**
	 * record が 1 件以上あるイベント種類で、配列の構文として加わるバイト数。
	 * 各配列の先頭要素にはカンマが付かないので、イベント側で数えたカンマ3つ分を差し引く。
	 */
	static final int ARRAYS_OVERHEAD = VALUE_OPEN.length() + SEQNUM_OPEN.length() + THREAD_OPEN.length()
			+ 3 * ARRAY_CLOSE.length() - EVENT_SEPARATOR_BYTES;

	/** イベント種類の行のうち、メタデータ以外で常に書く部分（freq / record の数値は別に数える） */
	private static final int KIND_FIXED_SYNTAX = FREQ_KEY.length() + RECORD_KEY.length() + KIND_CLOSE.length() + SEPARATOR_BYTES;

	// --- 設定 ---

	private final File traceFile;
	private final long capacity;
	private final int leaveRate;
	private final boolean compressMethods;
	private final boolean compressObjects;
	private final boolean keepLatest;
	private final PrometObjectRecordingStrategy keepObject;
	private final IErrorLogger logger;

	/** ファイル先頭と各一覧の枠（"[" や "]"）など、記録内容によらない部分のバイト数 */
	private final long headerBytes;
	private final String header;

	// --- DataInfo（weaver から通知される）。記録のロックとは別のロックで守る ---

	/**
	 * weaver は RuntimeWeaver のロックを持ったまま onCreated を呼ぶ。記録側はこのロガーのロックを持ったまま
	 * クラスロード（= RuntimeWeaver のロック）を起こし得るので、onCreated でロガーのロックを取ると
	 * デッドロックの恐れがある。そのため dataids だけは専用のロックで守る。
	 */
	private final Object dataInfoLock = new Object();
	private final ArrayList<DataInfo> dataids = new ArrayList<>(65536);

	// --- 記録状態（this のロックで守る） ---

	private ArrayList<ByteCapacityBuffer> buffers = new ArrayList<>();
	private BitSet methodsSeen = new BitSet();
	private ByteCapacityObjects objects;
	private ObjectIdMap idStrategyMap;
	private long seqnum;
	private final StringBuilder scratch = new StringBuilder(256);

	// 使用量の内訳
	private long methodItemBytes;
	private int methodCount;
	private long kindStaticBytes;
	private int kindCount;
	private long freqDigitBytes;
	private long recordDigitBytes;
	private int nonEmptyKinds;
	private long recordBytes;

	// 統計
	private int trimCount;
	private long lastC = -1;
	private boolean lastTrimKeptLatest;
	private boolean fixedOverflow;
	private boolean missingDataInfoWarned;
	private long lastWrittenBytes = -1;
	private long lastTrackedBytes = -1;

	private int saveCount;
	private boolean closed;

	/**
	 * @param traceFile       出力ファイル
	 * @param capacity        容量 B（バイト）。出力 JSON ファイルの上限
	 * @param leaveRate       削減時に record + objects の予算を（B − 固定費）の何 % にするか（1〜99。範囲外は 80）
	 * @param compressMethods メソッド情報を methods 一覧にまとめるか
	 * @param compressObjects オブジェクトの型名・文字列を objects 一覧にまとめるか
	 * @param keepLatest      容量に収まる場合だけ各イベント種類の最新1件を残すか
	 * @param keepObject      objects 圧縮 OFF のときのオブジェクトの保持方法（promet の keepobj と同じ）
	 * @param errorLogger     メッセージの出力先（null 可）
	 */
	public ByteCapacityLogger(File traceFile, long capacity, int leaveRate, boolean compressMethods,
			boolean compressObjects, boolean keepLatest, PrometObjectRecordingStrategy keepObject,
			IErrorLogger errorLogger) {
		this.traceFile = traceFile;
		this.capacity = Math.max(0, capacity);
		this.leaveRate = (leaveRate < 1 || leaveRate > 99) ? 80 : leaveRate;
		this.compressMethods = compressMethods;
		this.compressObjects = compressObjects;
		this.keepLatest = keepLatest;
		this.keepObject = (keepObject != null) ? keepObject : PrometObjectRecordingStrategy.Strong;
		this.logger = errorLogger;

		this.header = "{ \"format\":\"" + FORMAT_NAME + "\", \"version\":" + FORMAT_VERSION
				+ ", \"capacity\":" + this.capacity
				+ ", \"compress\":{\"methods\":" + compressMethods + ",\"objects\":" + compressObjects + "}";
		long h = Utf8Json.utf8Length(header) + EVENTS_OPEN.length() + LIST_CLOSE.length() + FILE_CLOSE.length();
		if (compressMethods) h += METHODS_OPEN.length() + LIST_CLOSE.length();
		if (compressObjects) h += OBJECTS_OPEN.length() + LIST_CLOSE.length();
		this.headerBytes = h;

		if (compressObjects) {
			objects = new ByteCapacityObjects();
		} else if (this.keepObject == PrometObjectRecordingStrategy.Id) {
			idStrategyMap = new ObjectIdMap(65536);
		}

		log("promet-byte: capacity=" + this.capacity + " bytes, leaverate=" + this.leaveRate
				+ ", compressmethods=" + compressMethods + ", compressobjects=" + compressObjects
				+ ", keeplatest=" + keepLatest
				+ (compressObjects ? "" : ", keepobj=" + this.keepObject));
	}

	private void log(String msg) {
		if (logger != null) logger.log(msg);
	}

	// --- DataInfo ---

	@Override
	public void onCreated(List<DataInfo> events) {
		synchronized (dataInfoLock) {
			dataids.addAll(events);
		}
	}

	private DataInfo getDataInfo(int dataId) {
		synchronized (dataInfoLock) {
			return (dataId < dataids.size()) ? dataids.get(dataId) : null;
		}
	}

	// --- 使用量 ---

	/** @return 固定費（記録内容によらない部分と、各イベント種類の行の record 以外）のバイト数 */
	public synchronized long getFixedBytes() {
		return fixedBytes();
	}

	/** @return 保持しているイベントの value・seqnum・thread のバイト数 */
	public synchronized long getRecordBytes() {
		return recordBytes;
	}

	/** @return objects 一覧のバイト数（objects 圧縮 OFF なら 0） */
	public synchronized long getObjectBytes() {
		return objectBytes();
	}

	/** @return 現在の内容を書き出したときのファイルサイズ（記録中に追跡している値） */
	public synchronized long getTrackedBytes() {
		return usage();
	}

	private long fixedBytes() {
		long f = headerBytes + kindStaticBytes + freqDigitBytes + recordDigitBytes + (long)ARRAYS_OVERHEAD * nonEmptyKinds;
		if (kindCount > 0) f -= SEPARATOR_BYTES;
		if (compressMethods) {
			f += methodItemBytes;
			if (methodCount > 0) f -= SEPARATOR_BYTES;
		}
		return f;
	}

	private long objectBytes() {
		return (objects != null) ? objects.exactBytes() : 0;
	}

	private long usage() {
		return fixedBytes() + recordBytes + objectBytes();
	}

	// --- イベント種類と固定費 ---

	/**
	 * dataId の buffer を返す。初めて観測したイベント種類なら buffer を作り、その固定費を加算する。
	 * @return DataInfo が見つからない場合は null（そのイベントは記録しない）
	 */
	private ByteCapacityBuffer getBuffer(int dataId, int valueKind) {
		while (dataId >= buffers.size()) {
			buffers.add(null);
		}
		ByteCapacityBuffer buf = buffers.get(dataId);
		if (buf != null) return buf;

		DataInfo d = getDataInfo(dataId);
		if (d == null) {
			if (!missingDataInfoWarned) {
				missingDataInfoWarned = true;
				log("promet-byte: no DataInfo for dataId=" + dataId + "; events without DataInfo are ignored.");
			}
			return null;
		}

		buf = new ByteCapacityBuffer(valueKind);
		buffers.set(dataId, buf);

		scratch.setLength(0);
		appendKindPrefix(scratch, d);
		kindStaticBytes += Utf8Json.utf8Length(scratch) + KIND_FIXED_SYNTAX;
		freqDigitBytes += 1;   // "0"
		recordDigitBytes += 1; // "0"
		kindCount++;

		if (compressMethods) {
			int m = d.getMethodId();
			if (!methodsSeen.get(m)) {
				methodsSeen.set(m);
				scratch.setLength(0);
				appendMethodItem(scratch, d);
				methodItemBytes += Utf8Json.utf8Length(scratch) + SEPARATOR_BYTES;
				methodCount++;
			}
		}
		return buf;
	}

	/**
	 * イベント種類の行のうち、freq の手前までを組み立てる。計測と書き出しの両方がこのメソッドを使う。
	 * methods 圧縮 OFF のときは promet（AbstractEventLogger.saveJson）と同じ並び。
	 */
	private void appendKindPrefix(final StringBuilder sb, DataInfo d) {
		sb.append('{');
		if (compressMethods) {
			sb.append("\"m\":").append(d.getMethodId());
		} else {
			appendMethodFields(sb, d);
		}
		sb.append(",\"line\":").append(d.getLine());
		sb.append(",\"inst\":").append(d.getInstructionIndex());
		sb.append(",\"event\":");
		Utf8Json.appendQuoted(sb, d.getEventType().name());
		if (d.getAttributes() != null) {
			sb.append(",\"attr\":{");
			d.getAttributes().foreach(new AttrProc() {
				private boolean first = true;

				private void key(String key) {
					if (!first) sb.append(',');
					first = false;
					Utf8Json.appendQuoted(sb, key);
					sb.append(':');
				}

				@Override
				public void process(String key, String value) {
					key(key);
					Utf8Json.appendQuoted(sb, value);
				}

				@Override
				public void process(String key, int value) {
					key(key);
					sb.append(value);
				}
			});
			sb.append('}');
		}
		sb.append(",\"valuetype\":");
		Utf8Json.appendQuoted(sb, d.getValueType());
	}

	/**
	 * loadedFrom から mhash までのメソッド情報（先頭のカンマなし）。
	 */
	private static void appendMethodFields(StringBuilder sb, DataInfo d) {
		sb.append("\"loadedFrom\":");
		Utf8Json.appendQuoted(sb, d.getFileContainer());
		sb.append(",\"filename\":");
		Utf8Json.appendQuoted(sb, d.getFileName());
		sb.append(",\"cname\":");
		Utf8Json.appendQuoted(sb, OpcodesUtil.getReadableTypeName(d.getMethodInfo().getClassName()));
		sb.append(",\"mname\":");
		Utf8Json.appendQuoted(sb, d.getMethodInfo().getMethodName());
		sb.append(",\"mdesc\":");
		Utf8Json.appendQuoted(sb, d.getMethodInfo().getMethodDesc());
		sb.append(",\"mhash\":");
		Utf8Json.appendQuoted(sb, d.getMethodInfo().getShortMethodHash());
	}

	/** methods 一覧の1行。 */
	private static void appendMethodItem(StringBuilder sb, DataInfo d) {
		sb.append("{\"id\":").append(d.getMethodId()).append(',');
		appendMethodFields(sb, d);
		sb.append('}');
	}

	// --- 記録 ---

	/**
	 * イベント1件を buffer に追加したあとの共通処理。桁数の変化を反映し、B を超えていれば削減する。
	 */
	private void afterAdd(ByteCapacityBuffer buf, int eventBytes) {
		if (Utf8Json.isPowerOfTen(buf.count())) freqDigitBytes++;
		int s = buf.size();
		if (s == 1) {
			nonEmptyKinds++;
		} else if (Utf8Json.isPowerOfTen(s)) {
			recordDigitBytes++;
		}
		recordBytes += eventBytes;
		if (usage() > capacity) {
			reduce();
		}
	}

	/** 固定費だけで B を超えたあと、freq だけを数える。 */
	private void countOnly(ByteCapacityBuffer buf) {
		buf.countOnly();
		if (Utf8Json.isPowerOfTen(buf.count())) freqDigitBytes++;
	}

	private int tailBytes(long seq, int thread) {
		return EVENT_SEPARATOR_BYTES + Utf8Json.decimalLength(seq) + Utf8Json.decimalLength(thread);
	}

	@Override
	public synchronized void recordEvent(int dataId, boolean value) {
		ByteCapacityBuffer buf = getBuffer(dataId, ByteCapacityBuffer.BOOLEAN);
		if (buf == null) return;
		if (fixedOverflow) { countOnly(buf); return; }
		long seq = seqnum++;
		int thread = ThreadId.get();
		int bytes = (value ? 4 : 5) + tailBytes(seq, thread);
		buf.addBoolean(value, seq, thread, bytes);
		afterAdd(buf, bytes);
	}

	@Override
	public synchronized void recordEvent(int dataId, byte value) {
		ByteCapacityBuffer buf = getBuffer(dataId, ByteCapacityBuffer.BYTE);
		if (buf == null) return;
		if (fixedOverflow) { countOnly(buf); return; }
		long seq = seqnum++;
		int thread = ThreadId.get();
		int bytes = Utf8Json.decimalLength(value) + tailBytes(seq, thread);
		buf.addByte(value, seq, thread, bytes);
		afterAdd(buf, bytes);
	}

	@Override
	public synchronized void recordEvent(int dataId, char value) {
		ByteCapacityBuffer buf = getBuffer(dataId, ByteCapacityBuffer.CHAR);
		if (buf == null) return;
		if (fixedOverflow) { countOnly(buf); return; }
		long seq = seqnum++;
		int thread = ThreadId.get();
		int bytes = Utf8Json.decimalLength(value) + tailBytes(seq, thread);
		buf.addChar(value, seq, thread, bytes);
		afterAdd(buf, bytes);
	}

	@Override
	public synchronized void recordEvent(int dataId, short value) {
		ByteCapacityBuffer buf = getBuffer(dataId, ByteCapacityBuffer.SHORT);
		if (buf == null) return;
		if (fixedOverflow) { countOnly(buf); return; }
		long seq = seqnum++;
		int thread = ThreadId.get();
		int bytes = Utf8Json.decimalLength(value) + tailBytes(seq, thread);
		buf.addShort(value, seq, thread, bytes);
		afterAdd(buf, bytes);
	}

	@Override
	public synchronized void recordEvent(int dataId, int value) {
		ByteCapacityBuffer buf = getBuffer(dataId, ByteCapacityBuffer.INT);
		if (buf == null) return;
		if (fixedOverflow) { countOnly(buf); return; }
		long seq = seqnum++;
		int thread = ThreadId.get();
		int bytes = Utf8Json.decimalLength(value) + tailBytes(seq, thread);
		buf.addInt(value, seq, thread, bytes);
		afterAdd(buf, bytes);
	}

	@Override
	public synchronized void recordEvent(int dataId, long value) {
		ByteCapacityBuffer buf = getBuffer(dataId, ByteCapacityBuffer.LONG);
		if (buf == null) return;
		if (fixedOverflow) { countOnly(buf); return; }
		long seq = seqnum++;
		int thread = ThreadId.get();
		int bytes = Utf8Json.decimalLength(value) + tailBytes(seq, thread);
		buf.addLong(value, seq, thread, bytes);
		afterAdd(buf, bytes);
	}

	@Override
	public synchronized void recordEvent(int dataId, float value) {
		ByteCapacityBuffer buf = getBuffer(dataId, ByteCapacityBuffer.FLOAT);
		if (buf == null) return;
		if (fixedOverflow) { countOnly(buf); return; }
		long seq = seqnum++;
		int thread = ThreadId.get();
		scratch.setLength(0);
		scratch.append(value);
		int bytes = scratch.length() + tailBytes(seq, thread);
		buf.addFloat(value, seq, thread, bytes);
		afterAdd(buf, bytes);
	}

	@Override
	public synchronized void recordEvent(int dataId, double value) {
		ByteCapacityBuffer buf = getBuffer(dataId, ByteCapacityBuffer.DOUBLE);
		if (buf == null) return;
		if (fixedOverflow) { countOnly(buf); return; }
		long seq = seqnum++;
		int thread = ThreadId.get();
		scratch.setLength(0);
		scratch.append(value);
		int bytes = scratch.length() + tailBytes(seq, thread);
		buf.addDouble(value, seq, thread, bytes);
		afterAdd(buf, bytes);
	}

	@Override
	public synchronized void recordEvent(int dataId, Object value) {
		if (compressObjects) {
			ByteCapacityBuffer buf = getBuffer(dataId, ByteCapacityBuffer.ENTRY);
			if (buf == null) return;
			if (fixedOverflow) { countOnly(buf); return; }
			long seq = seqnum++;
			int thread = ThreadId.get();
			Entry e = objects.acquire(value);
			int bytes = ((e == null) ? 4 : Utf8Json.decimalLength(e.id)) + tailBytes(seq, thread);
			buf.addEntry(e, seq, thread, bytes);
			afterAdd(buf, bytes);
		} else {
			ByteCapacityBuffer buf = getBuffer(dataId, ByteCapacityBuffer.OBJECT);
			if (buf == null) return;
			if (fixedOverflow) { countOnly(buf); return; }
			long seq = seqnum++;
			int thread = ThreadId.get();
			Object stored;
			if (value == null) {
				stored = null;
			} else if (keepObject == PrometObjectRecordingStrategy.Weak) {
				stored = new WeakReference<>(value);
			} else if (keepObject == PrometObjectRecordingStrategy.Id) {
				stored = idStrategyMap.getObjectId(value);
			} else {
				stored = value;
			}
			// Weak の場合、ここでは value が生きているので、GC 前の（最大の）表現で数える。
			scratch.setLength(0);
			ByteCapacityBuffer.appendObjectValue(scratch, stored, keepObject);
			long valueBytes = Utf8Json.utf8Length(scratch);
			int bytes = (int)Math.min(Integer.MAX_VALUE, valueBytes + tailBytes(seq, thread));
			buf.addObject(stored, seq, thread, bytes);
			afterAdd(buf, bytes);
		}
	}

	// --- 削減 ---

	private static final class Plan {
		final ByteCapacityBuffer buffer;
		final long total;

		Plan(ByteCapacityBuffer buffer, long total) {
			this.buffer = buffer;
			this.total = total;
		}
	}

	private static final Comparator<Plan> BY_TOTAL = new Comparator<Plan>() {
		@Override
		public int compare(Plan a, Plan b) {
			return Long.compare(a.total, b.total);
		}
	};

	private static final Comparator<Entry> BY_THRESHOLD = new Comparator<Entry>() {
		@Override
		public int compare(Entry a, Entry b) {
			return Long.compare(a.minThreshold, b.minThreshold);
		}
	};

	/**
	 * 共通上限 c の評価に使う、削減1回分の作業データ。
	 */
	private static final class Reduction {
		final Plan[] plans;          // total 昇順
		final long[] totals;         // plans[i].total
		final long[] totalPrefix;    // totals の累積和（長さ n+1）
		final boolean keepLatest;
		final long[] objThresholds;  // objects を残すのに必要な c（昇順）
		final long[] objPrefix;      // それに対応する bytes の累積和（長さ m+1）

		Reduction(Plan[] plans, boolean keepLatest, Entry[] entries) {
			this.plans = plans;
			this.keepLatest = keepLatest;
			int n = plans.length;
			totals = new long[n];
			totalPrefix = new long[n + 1];
			for (int i = 0; i < n; i++) {
				totals[i] = plans[i].total;
				totalPrefix[i + 1] = totalPrefix[i] + totals[i];
			}
			int m = entries.length;
			objThresholds = new long[m];
			objPrefix = new long[m + 1];
			for (int i = 0; i < m; i++) {
				objThresholds[i] = entries[i].minThreshold;
				objPrefix[i + 1] = objPrefix[i] + entries[i].bytes;
			}
		}

		/** @return buffer で c に対して残す件数 */
		int keepCount(ByteCapacityBuffer b, long c) {
			int q = b.countWithin(c);
			if (keepLatest && q == 0 && b.size() > 0) q = 1;
			return q;
		}

		/**
		 * @return c を共通上限にしたときの record + objects のバイト数。limit を超えた時点で打ち切る
		 */
		long evaluate(long c, long limit) {
			// total が c 以下の buffer はすべて残る
			int j = upperBound(totals, c);
			long sum = totalPrefix[j];
			for (int i = j; i < plans.length; i++) {
				ByteCapacityBuffer b = plans[i].buffer;
				sum += b.newestBytes(keepCount(b, c));
				if (sum > limit) return sum;
			}
			sum += objPrefix[upperBound(objThresholds, c)];
			return sum;
		}
	}

	/** 昇順配列で value 以下の要素数を返す */
	private static int upperBound(long[] sorted, long value) {
		int lo = 0;
		int hi = sorted.length;
		while (lo < hi) {
			int mid = (lo + hi) >>> 1;
			if (sorted[mid] <= value) lo = mid + 1; else hi = mid;
		}
		return lo;
	}

	/**
	 * 削減1回分の決定。共通上限 c と、最新1件保持を適用するか。
	 */
	static final class CapDecision {
		final long c;
		final boolean keepLatest;
		private final Reduction reduction;

		private CapDecision(long c, boolean keepLatest, Reduction reduction) {
			this.c = c;
			this.keepLatest = keepLatest;
			this.reduction = reduction;
		}

		/** @return buffer で残す件数（最新側から） */
		int keepCount(ByteCapacityBuffer b) {
			return reduction.keepCount(b, c);
		}
	}

	/**
	 * 保持イベントのある buffer 群に対して、Σ kept_i(c) + objects(c) ≦ budget を満たす最大の c を求める。
	 * buffer と objects の内容は変更しない（objects の entry の作業領域だけを書き換える）。
	 *
	 * @param nonEmpty          保持イベントが1件以上ある buffer
	 * @param objects           objects 圧縮 ON なら objects 一覧、OFF なら null
	 * @param budget            record + objects に使える予算（0 以上）
	 * @param keepLatestOption  最新1件保持のオプション
	 */
	static CapDecision decideCap(List<ByteCapacityBuffer> nonEmpty, ByteCapacityObjects objects, long budget,
			boolean keepLatestOption) {
		// 手順1: buffer を保持バイト数の昇順に並べる
		Plan[] plans = new Plan[nonEmpty.size()];
		long latestBytes = 0;
		for (int i = 0; i < plans.length; i++) {
			ByteCapacityBuffer b = nonEmpty.get(i);
			plans[i] = new Plan(b, b.storedBytes());
			latestBytes += b.newestBytes(1);
		}
		Arrays.sort(plans, BY_TOTAL);

		// 手順2: 各オブジェクトを残すために必要な c を求める（objects 圧縮 ON のみ）
		Entry[] entries = new Entry[0];
		long latestObjectBytes = 0;
		if (objects != null && objects.liveCount() > 0) {
			int stamp = objects.nextStamp();
			for (Plan p: plans) {
				p.buffer.markEntryThresholds(stamp);
			}
			entries = objects.liveEntries();
			for (Entry e: entries) {
				if (e.newestRef) latestObjectBytes += e.bytes;
			}
		}

		// 手順3: 最新1件保持（ソフトなルール）を今回適用できるか
		boolean keep1 = keepLatestOption && (latestBytes + latestObjectBytes <= budget);
		if (keep1) {
			for (Entry e: entries) {
				if (e.newestRef) e.minThreshold = 0;
			}
		}
		Arrays.sort(entries, BY_THRESHOLD);

		// 手順4: 二分探索。c = 0 は常に条件を満たす（keep1 ならその判定で確認済み、
		// そうでなければ何も残らず、entry の閾値は 1 以上なので objects も 0）。
		Reduction r = new Reduction(plans, keep1, entries);
		long lo = 0;
		long hi = (plans.length == 0) ? 0 : plans[plans.length - 1].total;
		while (lo < hi) {
			long mid = lo + (hi - lo + 1) / 2;
			if (r.evaluate(mid, budget) <= budget) {
				lo = mid;
			} else {
				hi = mid - 1;
			}
		}
		return new CapDecision(lo, keep1, r);
	}

	/**
	 * 使用量が B を超えたときの削減。
	 */
	private void reduce() {
		long fixed = fixedBytes();
		if (fixed > capacity) {
			enterFixedOverflow(fixed);
			return;
		}
		long available = capacity - fixed;
		long budget = (available > Long.MAX_VALUE / 100) ? (available / 100) * leaveRate : (available * leaveRate) / 100;

		ArrayList<ByteCapacityBuffer> nonEmpty = new ArrayList<>();
		for (ByteCapacityBuffer b: buffers) {
			if (b != null && b.size() > 0) nonEmpty.add(b);
		}
		CapDecision decision = decideCap(nonEmpty, objects, budget, keepLatest);

		// 各 buffer を古い側から削る
		for (ByteCapacityBuffer b: nonEmpty) {
			int before = b.size();
			int keep = decision.keepCount(b);
			if (keep >= before) continue;
			recordBytes -= b.dropOldest(before - keep, objects);
			onRecordCountChanged(before, keep);
		}

		trimCount++;
		lastC = decision.c;
		lastTrimKeptLatest = decision.keepLatest;

		long after = usage();
		if (after > capacity) {
			// 設計上は起こらない（固定費が B 以下なら予算は 0 以上で、c = 0 は必ず条件を満たす）
			log("promet-byte: ERROR: usage " + after + " bytes still exceeds capacity " + capacity + " after reduction.");
		}
	}

	/** record の件数が before から after に変わったときに、record 欄の桁数と配列の構文の分を更新する */
	private void onRecordCountChanged(int before, int after) {
		recordDigitBytes += Utf8Json.decimalLength(after) - Utf8Json.decimalLength(before);
		if (before > 0 && after == 0) nonEmptyKinds--;
		if (before == 0 && after > 0) nonEmptyKinds++;
	}

	/**
	 * 固定費だけで B を超えた。record をすべて捨て、以降は freq だけを数える。
	 */
	private void enterFixedOverflow(long fixed) {
		fixedOverflow = true;
		for (ByteCapacityBuffer b: buffers) {
			if (b == null || b.size() == 0) continue;
			int before = b.size();
			recordBytes -= b.dropOldest(before, objects);
			onRecordCountChanged(before, 0);
		}
		log("promet-byte: WARNING: the fixed cost alone (" + fixed + " bytes; " + kindCount + " event kinds"
				+ (compressMethods ? ", " + methodCount + " methods" : "") + ") exceeds the capacity " + capacity
				+ " bytes. All records are discarded and only event frequencies (freq) are collected from now on."
				+ " The output will exceed the capacity. This warning is reported only once.");
	}

	// --- 書き出し ---

	private void writeJson(Writer w) throws IOException {
		ArrayList<DataInfo> infos;
		synchronized (dataInfoLock) {
			infos = new ArrayList<>(dataids);
		}
		JsonOut out = new JsonOut(w);
		StringBuilder sb = out.sb;
		sb.append(header);

		if (compressMethods) {
			sb.append(METHODS_OPEN);
			BitSet written = new BitSet();
			boolean first = true;
			for (int i = 0; i < buffers.size(); i++) {
				if (buffers.get(i) == null) continue;
				DataInfo d = infos.get(i);
				int m = d.getMethodId();
				if (written.get(m)) continue;
				written.set(m);
				if (!first) sb.append(ITEM_SEPARATOR);
				first = false;
				appendMethodItem(sb, d);
				out.maybeFlush();
			}
			sb.append(LIST_CLOSE);
		}

		if (compressObjects) {
			sb.append(OBJECTS_OPEN);
			boolean first = true;
			for (Entry e: objects.liveEntriesSortedById()) {
				if (!first) sb.append(ITEM_SEPARATOR);
				first = false;
				ByteCapacityObjects.appendItem(sb, e);
				out.maybeFlush();
			}
			sb.append(LIST_CLOSE);
		}

		sb.append(EVENTS_OPEN);
		boolean first = true;
		for (int i = 0; i < buffers.size(); i++) {
			ByteCapacityBuffer buf = buffers.get(i);
			if (buf == null) continue;
			if (!first) sb.append(ITEM_SEPARATOR);
			first = false;
			appendKindPrefix(sb, infos.get(i));
			sb.append(FREQ_KEY).append(buf.count());
			sb.append(RECORD_KEY).append(buf.size());
			if (buf.size() > 0) {
				buf.appendRecords(out, keepObject);
			}
			sb.append(KIND_CLOSE);
			out.maybeFlush();
		}
		sb.append(LIST_CLOSE).append(FILE_CLOSE);
		out.flush();
	}

	/**
	 * f に書き出し、実際のファイルサイズを追跡値・容量と比べてログに残す。
	 */
	private void writeFile(File f) {
		long tracked = usage();
		try (Writer w = new OutputStreamWriter(new BufferedOutputStream(new FileOutputStream(f), 1 << 16), StandardCharsets.UTF_8)) {
			writeJson(w);
		} catch (IOException e) {
			if (logger != null) logger.log(e);
			return;
		}
		long actual = f.length();
		lastTrackedBytes = tracked;
		lastWrittenBytes = actual;

		log("promet-byte: wrote " + f.getAbsolutePath() + ": " + actual + " bytes (capacity " + capacity
				+ ", tracked " + tracked + ", diff " + (tracked - actual) + "; fixed " + fixedBytes()
				+ ", record " + recordBytes + ", objects " + objectBytes()
				+ "; event kinds " + kindCount + ", non-empty " + nonEmptyKinds
				+ (compressMethods ? ", methods " + methodCount : "")
				+ (objects != null ? ", objects " + objects.liveCount() : "")
				+ "; reductions " + trimCount + ", last c " + lastC + ", last keeplatest applied " + lastTrimKeptLatest
				+ (fixedOverflow ? "; fixed cost overflow" : "") + ")");
		if (actual > capacity) {
			if (fixedOverflow) {
				log("promet-byte: WARNING: the output exceeds the capacity because the fixed cost alone exceeds it.");
			} else {
				log("promet-byte: ERROR: the output exceeds the capacity by " + (actual - capacity) + " bytes.");
			}
		}
		if (actual != tracked && keepObject != PrometObjectRecordingStrategy.Weak) {
			// Weak では GC されたオブジェクトが {"id":"<GC>"} と短く書かれるので、実サイズが小さくなるのは正常
			log("promet-byte: WARNING: the tracked size differs from the actual file size by " + (tracked - actual) + " bytes.");
		}
	}

	@Override
	public synchronized void save(boolean resetTrace) {
		saveCount++;
		writeFile(new File(traceFile.getAbsolutePath() + "." + saveCount + ".json"));
		if (resetTrace) {
			reset();
		}
	}

	/**
	 * 区間のリセット（logsave=partial）。記録内容と使用量を空に戻す。オブジェクト id の割り当てと seqnum は引き継ぐ。
	 */
	private void reset() {
		buffers = new ArrayList<>();
		methodsSeen = new BitSet();
		if (objects != null) objects.clear();
		methodItemBytes = 0;
		methodCount = 0;
		kindStaticBytes = 0;
		kindCount = 0;
		freqDigitBytes = 0;
		recordDigitBytes = 0;
		nonEmptyKinds = 0;
		recordBytes = 0;
		fixedOverflow = false;
	}

	@Override
	public synchronized void close() {
		if (closed) return;
		closed = true;
		writeFile(traceFile);
		if (objects != null) objects.close();
		if (idStrategyMap != null) idStrategyMap.close();
	}

	// --- テスト・評価用 ---

	/** @return 削減を実行した回数 */
	public synchronized int getTrimCount() {
		return trimCount;
	}

	/** @return 直近の削減で決まった共通上限 c。削減していなければ -1 */
	public synchronized long getLastC() {
		return lastC;
	}

	/** @return 直近の削減で最新1件保持を適用できたか */
	public synchronized boolean isLastTrimKeptLatest() {
		return lastTrimKeptLatest;
	}

	/** @return 固定費だけで B を超え、freq だけを数える状態になったか */
	public synchronized boolean isFixedOverflow() {
		return fixedOverflow;
	}

	/** @return 直近に書き出したファイルの実サイズ。未書き出しなら -1 */
	public synchronized long getLastWrittenBytes() {
		return lastWrittenBytes;
	}

	/** @return 直近に書き出したときの追跡値。未書き出しなら -1 */
	public synchronized long getLastTrackedBytes() {
		return lastTrackedBytes;
	}

	public long getCapacity() {
		return capacity;
	}
}

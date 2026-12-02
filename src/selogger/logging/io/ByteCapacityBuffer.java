package selogger.logging.io;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Arrays;

import selogger.logging.io.ByteCapacityObjects.Entry;
import selogger.logging.io.ProposedMethodLogger.PrometObjectRecordingStrategy;
import selogger.logging.util.ObjectId;
import selogger.logging.util.Utf8Json;

/**
 * 容量制御モード（promet-byte）で、イベント種類（dataId）ごとのイベントを保持する buffer。
 *
 * <p>promet の {@link ProposedMethodBuffer} とは独立したクラスで、promet の挙動には影響しない。</p>
 *
 * <ul>
 * <li>イベントは古い順に物理インデックス 0..size-1 に並べる（リングにはしない）。
 *     古い側から捨てるときは配列を前に詰める。</li>
 * <li>イベントごとのバイト数は累積和 cum で持つ。cum[0] は最古のイベントより前の累積値、
 *     cum[k+1] は k 番目のイベントまでの累積値。最新側から q 件のバイト数は
 *     cum[size] - cum[size-q] で O(1)、「c バイト以内に収まる最新側の件数」は二分探索で O(log n)。</li>
 * <li>1件のバイト数は、出力時の value / seqnum / thread の各配列での表現と区切りのカンマ3つ
 *     （各配列の先頭要素だけはカンマが付かないが、その差はイベント種類ごとの固定費側で差し引く）。</li>
 * </ul>
 *
 * <p>同期は呼び出し側（{@link ByteCapacityLogger}）のロックに任せる。</p>
 */
final class ByteCapacityBuffer {

	static final int BOOLEAN = 0;
	static final int BYTE = 1;
	static final int CHAR = 2;
	static final int SHORT = 3;
	static final int INT = 4;
	static final int LONG = 5;
	static final int FLOAT = 6;
	static final int DOUBLE = 7;
	/** objects 圧縮 OFF：オブジェクト（keepobj に応じて実体 / WeakReference / ObjectId）を保持 */
	static final int OBJECT = 8;
	/** objects 圧縮 ON：objects 一覧の {@link Entry} を保持 */
	static final int ENTRY = 9;

	private static final int INITIAL_CAPACITY = 8;

	private final int valueKind;

	/** 値の配列。最初のイベントを保持するまで確保しない（freq だけのイベント種類のメモリを節約するため） */
	private Object values;
	private long[] seqnums;
	private int[] threads;
	/** 長さ capacity + 1 の累積バイト数 */
	private long[] cum;
	private int capacity;

	private int size;
	private long count;

	ByteCapacityBuffer(int valueKind) {
		this.valueKind = valueKind;
	}

	int valueKind() {
		return valueKind;
	}

	/** @return 累積発生回数（freq） */
	long count() {
		return count;
	}

	/** @return 保持しているイベント数（record） */
	int size() {
		return size;
	}

	/** @return 保持しているイベントのバイト数の合計 */
	long storedBytes() {
		return (size == 0) ? 0 : cum[size] - cum[0];
	}

	/** @return 最新側から q 件（0 &lt;= q &lt;= size）のバイト数 */
	long newestBytes(int q) {
		return (q == 0) ? 0 : cum[size] - cum[size - q];
	}

	/**
	 * @return 最新側からの累積バイト数が c 以下になる最大の件数
	 */
	int countWithin(long c) {
		if (size == 0) return 0;
		long target = cum[size] - c;
		// cum[p] >= target を満たす最小の p を探す。残すのは p..size-1
		int lo = 0;
		int hi = size;
		while (lo < hi) {
			int mid = (lo + hi) >>> 1;
			if (cum[mid] >= target) {
				hi = mid;
			} else {
				lo = mid + 1;
			}
		}
		return size - lo;
	}

	/**
	 * objects 圧縮 ON のとき、各 entry を残すために必要な c（最新側からの累積バイト数の最小値）と、
	 * 最新イベントから参照されているかを entry の作業領域に書き込む。
	 */
	void markEntryThresholds(int stamp) {
		if (valueKind != ENTRY || size == 0) return;
		Entry[] entries = (Entry[])values;
		long newest = cum[size];
		for (int i = size - 1; i >= 0; i--) {
			Entry e = entries[i];
			if (e == null) continue;
			long threshold = newest - cum[i];
			boolean isNewest = (i == size - 1);
			if (e.stamp != stamp) {
				e.stamp = stamp;
				e.minThreshold = threshold;
				e.newestRef = isNewest;
			} else {
				if (threshold < e.minThreshold) e.minThreshold = threshold;
				if (isNewest) e.newestRef = true;
			}
		}
	}

	// --- 追加 ---

	void countOnly() {
		count++;
	}

	/**
	 * 追加先の物理インデックスを返し、累積バイト数を更新する。
	 */
	private int prepareSlot(int bytes) {
		count++;
		if (size == capacity) {
			resize(Math.max(INITIAL_CAPACITY, capacity * 2));
		}
		cum[size + 1] = cum[size] + bytes;
		return size++;
	}

	void addBoolean(boolean v, long seq, int thread, int bytes) {
		int i = prepareSlot(bytes);
		((boolean[])values)[i] = v;
		seqnums[i] = seq;
		threads[i] = thread;
	}

	void addByte(byte v, long seq, int thread, int bytes) {
		int i = prepareSlot(bytes);
		((byte[])values)[i] = v;
		seqnums[i] = seq;
		threads[i] = thread;
	}

	void addChar(char v, long seq, int thread, int bytes) {
		int i = prepareSlot(bytes);
		((char[])values)[i] = v;
		seqnums[i] = seq;
		threads[i] = thread;
	}

	void addShort(short v, long seq, int thread, int bytes) {
		int i = prepareSlot(bytes);
		((short[])values)[i] = v;
		seqnums[i] = seq;
		threads[i] = thread;
	}

	void addInt(int v, long seq, int thread, int bytes) {
		int i = prepareSlot(bytes);
		((int[])values)[i] = v;
		seqnums[i] = seq;
		threads[i] = thread;
	}

	void addLong(long v, long seq, int thread, int bytes) {
		int i = prepareSlot(bytes);
		((long[])values)[i] = v;
		seqnums[i] = seq;
		threads[i] = thread;
	}

	void addFloat(float v, long seq, int thread, int bytes) {
		int i = prepareSlot(bytes);
		((float[])values)[i] = v;
		seqnums[i] = seq;
		threads[i] = thread;
	}

	void addDouble(double v, long seq, int thread, int bytes) {
		int i = prepareSlot(bytes);
		((double[])values)[i] = v;
		seqnums[i] = seq;
		threads[i] = thread;
	}

	void addObject(Object stored, long seq, int thread, int bytes) {
		int i = prepareSlot(bytes);
		((Object[])values)[i] = stored;
		seqnums[i] = seq;
		threads[i] = thread;
	}

	void addEntry(Entry e, long seq, int thread, int bytes) {
		int i = prepareSlot(bytes);
		((Entry[])values)[i] = e;
		seqnums[i] = seq;
		threads[i] = thread;
	}

	// --- 削減 ---

	/**
	 * 古い側から d 件捨てる。objects 圧縮 ON なら、捨てたイベントが参照していた entry の参照カウントを減らす。
	 * @return 捨てたイベントのバイト数の合計
	 */
	long dropOldest(int d, ByteCapacityObjects objects) {
		d = Math.min(d, size);
		if (d <= 0) return 0;
		long droppedBytes = cum[d] - cum[0];

		if (valueKind == ENTRY && objects != null) {
			Entry[] entries = (Entry[])values;
			for (int i = 0; i < d; i++) {
				objects.release(entries[i]);
			}
		}

		int keep = size - d;
		if (keep > 0 && keep * 4 < capacity && capacity > INITIAL_CAPACITY) {
			// 大きく減ったら配列を縮めてメモリを返す
			int newCapacity = Math.max(INITIAL_CAPACITY, keep * 2);
			Object newValues = newValueArray(newCapacity);
			long[] newSeqnums = new long[newCapacity];
			int[] newThreads = new int[newCapacity];
			long[] newCum = new long[newCapacity + 1];
			System.arraycopy(values, d, newValues, 0, keep);
			System.arraycopy(seqnums, d, newSeqnums, 0, keep);
			System.arraycopy(threads, d, newThreads, 0, keep);
			System.arraycopy(cum, d, newCum, 0, keep + 1);
			values = newValues;
			seqnums = newSeqnums;
			threads = newThreads;
			cum = newCum;
			capacity = newCapacity;
		} else if (keep > 0) {
			System.arraycopy(values, d, values, 0, keep);
			System.arraycopy(seqnums, d, seqnums, 0, keep);
			System.arraycopy(threads, d, threads, 0, keep);
			System.arraycopy(cum, d, cum, 0, keep + 1);
			if (values instanceof Object[]) {
				// 詰めたあとの末尾に残った参照を消し、GC を妨げないようにする
				Arrays.fill((Object[])values, keep, size, null);
			}
		} else {
			releaseStorage();
		}
		size = keep;
		return droppedBytes;
	}

	/**
	 * 保持しているイベントをすべて捨て、配列を解放する。count（freq）は残す。
	 * 呼び出し側は先に {@link #dropOldest(int, ByteCapacityObjects)} で参照カウントを処理すること。
	 */
	private void releaseStorage() {
		values = null;
		seqnums = null;
		threads = null;
		cum = null;
		capacity = 0;
		size = 0;
	}

	private void resize(int newCapacity) {
		if (values == null) {
			values = newValueArray(newCapacity);
			seqnums = new long[newCapacity];
			threads = new int[newCapacity];
			cum = new long[newCapacity + 1];
		} else {
			Object newValues = newValueArray(newCapacity);
			System.arraycopy(values, 0, newValues, 0, size);
			values = newValues;
			seqnums = Arrays.copyOf(seqnums, newCapacity);
			threads = Arrays.copyOf(threads, newCapacity);
			cum = Arrays.copyOf(cum, newCapacity + 1);
		}
		capacity = newCapacity;
	}

	private Object newValueArray(int n) {
		switch (valueKind) {
		case BOOLEAN: return new boolean[n];
		case BYTE: return new byte[n];
		case CHAR: return new char[n];
		case SHORT: return new short[n];
		case INT: return new int[n];
		case LONG: return new long[n];
		case FLOAT: return new float[n];
		case DOUBLE: return new double[n];
		case ENTRY: return new Entry[n];
		default: return new Object[n];
		}
	}

	// --- 値の表現（計測と書き出しで共有する） ---

	/**
	 * objects 圧縮 OFF のときのオブジェクト値の表現。promet（{@link ProposedMethodBuffer#writeJson}）と同じ形式。
	 * ただし type と str は必ずエスケープする（promet は Id 戦略で str をエスケープしないため、
	 * 特殊文字を含む文字列で JSON が壊れる）。通常の型名・文字列では promet と同じバイト列になる。
	 */
	static void appendObjectValue(StringBuilder sb, Object stored, PrometObjectRecordingStrategy strategy) {
		if (stored == null) {
			sb.append("null");
			return;
		}
		if (strategy == PrometObjectRecordingStrategy.Id && stored instanceof ObjectId) {
			ObjectId id = (ObjectId)stored;
			sb.append("{\"id\":\"").append(id.getId()).append("\",\"type\":");
			Utf8Json.appendQuoted(sb, id.getClassName());
			if (id.getContent() != null) {
				sb.append(",\"str\":");
				Utf8Json.appendQuoted(sb, id.getContent());
			}
			sb.append('}');
			return;
		}
		Object o = stored;
		if (strategy == PrometObjectRecordingStrategy.Weak && o instanceof WeakReference) {
			o = ((WeakReference<?>)o).get();
		}
		if (o == null) {
			sb.append("{\"id\":\"<GC>\"}");
			return;
		}
		sb.append("{\"id\":\"").append(Integer.toHexString(System.identityHashCode(o))).append("\",\"type\":");
		Utf8Json.appendQuoted(sb, o.getClass().getName());
		if (o instanceof String) {
			sb.append(",\"str\":");
			Utf8Json.appendQuoted(sb, (String)o);
		}
		sb.append('}');
	}

	/**
	 * value / seqnum / thread の3つの配列を書き出す（size &gt; 0 のときだけ呼ぶ）。
	 */
	void appendRecords(JsonOut out, PrometObjectRecordingStrategy strategy) throws IOException {
		StringBuilder sb = out.sb;
		sb.append(ByteCapacityLogger.VALUE_OPEN);
		for (int i = 0; i < size; i++) {
			if (i > 0) sb.append(',');
			appendValue(sb, i, strategy);
			out.maybeFlush();
		}
		sb.append(ByteCapacityLogger.ARRAY_CLOSE);

		sb.append(ByteCapacityLogger.SEQNUM_OPEN);
		for (int i = 0; i < size; i++) {
			if (i > 0) sb.append(',');
			sb.append(seqnums[i]);
			out.maybeFlush();
		}
		sb.append(ByteCapacityLogger.ARRAY_CLOSE);

		sb.append(ByteCapacityLogger.THREAD_OPEN);
		for (int i = 0; i < size; i++) {
			if (i > 0) sb.append(',');
			sb.append(threads[i]);
			out.maybeFlush();
		}
		sb.append(ByteCapacityLogger.ARRAY_CLOSE);
	}

	private void appendValue(StringBuilder sb, int i, PrometObjectRecordingStrategy strategy) {
		switch (valueKind) {
		case BOOLEAN: sb.append(((boolean[])values)[i]); break;
		case BYTE: sb.append((int)((byte[])values)[i]); break;
		case CHAR: sb.append((int)((char[])values)[i]); break;
		case SHORT: sb.append((int)((short[])values)[i]); break;
		case INT: sb.append(((int[])values)[i]); break;
		case LONG: sb.append(((long[])values)[i]); break;
		case FLOAT: sb.append(((float[])values)[i]); break;
		case DOUBLE: sb.append(((double[])values)[i]); break;
		case ENTRY: {
			Entry e = ((Entry[])values)[i];
			if (e == null) sb.append("null"); else sb.append(e.id);
			break;
		}
		default:
			appendObjectValue(sb, ((Object[])values)[i], strategy);
		}
	}

	/**
	 * 書き出し用の StringBuilder。一定量たまったら Writer に流して、巨大なトレースでもメモリを使いすぎないようにする。
	 */
	static final class JsonOut {
		private static final int FLUSH_THRESHOLD = 1 << 16;
		final StringBuilder sb = new StringBuilder(FLUSH_THRESHOLD + 1024);
		private final java.io.Writer w;

		JsonOut(java.io.Writer w) {
			this.w = w;
		}

		void maybeFlush() throws IOException {
			if (sb.length() >= FLUSH_THRESHOLD) flush();
		}

		void flush() throws IOException {
			w.append(sb);
			sb.setLength(0);
		}
	}
}

package selogger.logging.io;

import java.util.Arrays;
import java.util.Comparator;

import selogger.logging.util.ObjectIdMap;
import selogger.logging.util.Utf8Json;

/**
 * 容量制御モード（promet-byte）で objects 圧縮が ON のときの objects 一覧。
 *
 * <ul>
 * <li>オブジェクトの id は {@link ObjectIdMap} で振る。弱参照・同一性（==）比較・1 始まりの連番で、
 *     getId は synchronized なので複数スレッドからの記録でも安全に使える。
 *     ユーザコードの equals / hashCode は呼ばない。</li>
 * <li>一覧に載るのは、いま保持しているイベントから参照されているオブジェクトだけ。
 *     参照カウントが 0 になったら一覧から外し、そのバイト数を差し引く。</li>
 * <li>型名と文字列の中身は、初めて参照されたときに確定させて {@link Entry} に持つ。
 *     記録対象のオブジェクト自体は保持しないので、GC を妨げない（String の中身だけは
 *     参照されている間だけ保持する）。String 以外は型名だけを書く（promet と同じ扱い）。</li>
 * </ul>
 *
 * <p>呼び出し側（{@link ByteCapacityLogger}）のロックの中から使う前提で、このクラス自体は同期しない。</p>
 */
final class ByteCapacityObjects {

	/** 各一覧の行の区切り（",\n"）のバイト数 */
	static final int SEPARATOR_BYTES = 2;

	/**
	 * objects 一覧の1行。bytes は行のバイト数に区切りの2バイトを足した値。
	 */
	static final class Entry {
		final long id;
		final String type;
		final String str;
		final int bytes;
		int refCount;

		/** trim 用の作業領域：この entry を残すために必要な最小の c */
		long minThreshold;
		/** trim 用の作業領域：どれかのイベント種類の最新イベントから参照されているか */
		boolean newestRef;
		/** trim 用の作業領域：作業領域が今回の trim で書かれたものかを判定する印 */
		int stamp;

		private Entry(long id, String type, String str, int bytes) {
			this.id = id;
			this.type = type;
			this.str = str;
			this.bytes = bytes;
		}
	}

	static final Comparator<Entry> BY_ID = new Comparator<Entry>() {
		@Override
		public int compare(Entry a, Entry b) {
			return Long.compare(a.id, b.id);
		}
	};

	private final ObjectIdMap ids;
	private final StringBuilder scratch = new StringBuilder(256);

	// id -> Entry の開番地法ハッシュ表。キー 0 は空きを表す（ObjectIdMap の id は 1 始まり）。
	private long[] keys;
	private Entry[] values;
	private int size;
	private int mask;

	/** 一覧に載っている entry の bytes の合計（各行の区切り2バイトを含む） */
	private long totalBytes;

	private int stamp;

	ByteCapacityObjects() {
		this.ids = new ObjectIdMap(65536);
		allocate(1024);
	}

	private void allocate(int capacity) {
		keys = new long[capacity];
		values = new Entry[capacity];
		mask = capacity - 1;
		size = 0;
	}

	/**
	 * オブジェクト o を参照するイベントを1件保持するときに呼ぶ。参照カウントを1増やす。
	 * @return o に対応する entry。o が null なら null（value には null と書く）
	 */
	Entry acquire(Object o) {
		if (o == null) return null;
		long id = ids.getId(o);
		Entry e = get(id);
		if (e == null) {
			String type = o.getClass().getName();
			String str = (o instanceof String) ? (String)o : null;
			scratch.setLength(0);
			appendItem(scratch, id, type, str);
			int bytes = (int)Math.min(Integer.MAX_VALUE, Utf8Json.utf8Length(scratch) + SEPARATOR_BYTES);
			e = new Entry(id, type, str, bytes);
			put(e);
			totalBytes += e.bytes;
		}
		e.refCount++;
		return e;
	}

	/**
	 * e を参照するイベントを1件捨てたときに呼ぶ。参照カウントが 0 になったら一覧から外す。
	 */
	void release(Entry e) {
		if (e == null) return;
		e.refCount--;
		if (e.refCount == 0) {
			remove(e.id);
			totalBytes -= e.bytes;
		}
	}

	/** @return 一覧に載っているオブジェクトの数 */
	int liveCount() {
		return size;
	}

	/**
	 * @return objects 一覧の各行が占める正確なバイト数（行の区切りを含み、最後の行の区切りは含まない）
	 */
	long exactBytes() {
		return (size == 0) ? 0 : totalBytes - SEPARATOR_BYTES;
	}

	/** trim のたびに新しい印を払い出す */
	int nextStamp() {
		stamp++;
		if (stamp == 0) stamp = 1;
		return stamp;
	}

	/** @return 一覧に載っている entry のスナップショット（順不同） */
	Entry[] liveEntries() {
		Entry[] result = new Entry[size];
		int n = 0;
		for (Entry e: values) {
			if (e != null) result[n++] = e;
		}
		return result;
	}

	/** @return id 昇順に並べた一覧（書き出し用） */
	Entry[] liveEntriesSortedById() {
		Entry[] result = liveEntries();
		Arrays.sort(result, BY_ID);
		return result;
	}

	/**
	 * 一覧を空にする（save(true) で区間をリセットしたとき用）。id の割り当ては引き継ぐ。
	 */
	void clear() {
		allocate(1024);
		totalBytes = 0;
	}

	void close() {
		ids.close();
	}

	/**
	 * objects 一覧の1行を組み立てる。計測（acquire）と書き出しの両方がこのメソッドを使う。
	 */
	static void appendItem(StringBuilder sb, long id, String type, String str) {
		sb.append("{\"id\":").append(id).append(",\"type\":");
		Utf8Json.appendQuoted(sb, type);
		if (str != null) {
			sb.append(",\"str\":");
			Utf8Json.appendQuoted(sb, str);
		}
		sb.append('}');
	}

	static void appendItem(StringBuilder sb, Entry e) {
		appendItem(sb, e.id, e.type, e.str);
	}

	// --- id -> Entry のハッシュ表（線形探索・後方シフト削除） ---

	private static int hash(long key) {
		long h = key * 0x9E3779B97F4A7C15L;
		return (int)(h ^ (h >>> 32));
	}

	private Entry get(long key) {
		int i = hash(key) & mask;
		while (keys[i] != 0) {
			if (keys[i] == key) return values[i];
			i = (i + 1) & mask;
		}
		return null;
	}

	private void put(Entry e) {
		if ((size + 1) * 2 > keys.length) {
			grow();
		}
		int i = hash(e.id) & mask;
		while (keys[i] != 0) {
			i = (i + 1) & mask;
		}
		keys[i] = e.id;
		values[i] = e;
		size++;
	}

	private void grow() {
		long[] oldKeys = keys;
		Entry[] oldValues = values;
		allocate(oldKeys.length * 2);
		for (int j = 0; j < oldKeys.length; j++) {
			if (oldKeys[j] != 0) put(oldValues[j]);
		}
	}

	private void remove(long key) {
		int i = hash(key) & mask;
		while (keys[i] != key) {
			if (keys[i] == 0) return;
			i = (i + 1) & mask;
		}
		keys[i] = 0;
		values[i] = null;
		size--;

		// 後方シフト：削除位置より後ろにある同じクラスタの要素を、本来の位置に近づける。
		int j = i;
		while (true) {
			j = (j + 1) & mask;
			if (keys[j] == 0) return;
			int home = hash(keys[j]) & mask;
			// home が (i, j] の範囲（循環）にあるなら、その要素は動かさなくてよい
			boolean inRange = (i <= j) ? (i < home && home <= j) : (i < home || home <= j);
			if (!inRange) {
				keys[i] = keys[j];
				values[i] = values[j];
				keys[j] = 0;
				values[j] = null;
				i = j;
			}
		}
	}
}

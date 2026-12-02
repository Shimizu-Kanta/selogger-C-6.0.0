package selogger.logging.util;

import com.fasterxml.jackson.core.io.JsonStringEncoder;

/**
 * JSON 文字列の組み立てと、UTF-8 で書き出したときのバイト数の計算をまとめたユーティリティ。
 *
 * <p>容量制御モード（promet-byte）では、記録中に数えたバイト数と実際に書き出すバイト数が
 * 一致しなければ容量 B を守れない。そのため、書き出し側と計測側は必ずこのクラスの同じ
 * メソッドを通して文字列を組み立てる。</p>
 *
 * <ul>
 * <li>エスケープは既存の {@link JsonBuffer#writeEscapedStringField(String, String)} と同じ
 *     Jackson の {@link JsonStringEncoder} を使う。制御文字・{@code "}・{@code \} だけを
 *     エスケープし、{@code <} などの HTML 向けエスケープや非ASCII文字の {@code \}uXXXX 変換はしない。</li>
 * <li>バイト数は、{@link java.io.OutputStreamWriter} に UTF-8 を指定して書き出した場合と
 *     同じ値を返す。対になっていないサロゲートは、書き出し時に {@code ?}（1バイト）へ
 *     置き換えられるので 1 と数える。</li>
 * </ul>
 */
public final class Utf8Json {

	private Utf8Json() {
	}

	/**
	 * 文字列を JSON の文字列リテラルの中身としてエスケープし、sb に追記する（前後の引用符は付けない）。
	 * null は既存の promet 出力に合わせて "null" という文字列として扱う。
	 */
	public static void appendEscaped(StringBuilder sb, String s) {
		if (s == null) {
			sb.append("null");
		} else {
			JsonStringEncoder.getInstance().quoteAsString(s, sb);
		}
	}

	/**
	 * sb に {@code "s"} の形で文字列リテラルを追記する。
	 */
	public static void appendQuoted(StringBuilder sb, String s) {
		sb.append('"');
		appendEscaped(sb, s);
		sb.append('"');
	}

	/**
	 * UTF-8 の OutputStreamWriter で書き出したときのバイト数を返す。
	 * 対になっていないサロゲートは書き出し時に '?' に置き換わるので 1 バイトと数える。
	 */
	public static long utf8Length(CharSequence s) {
		long n = 0;
		int len = s.length();
		for (int i = 0; i < len; i++) {
			char c = s.charAt(i);
			if (c < 0x80) {
				n += 1;
			} else if (c < 0x800) {
				n += 2;
			} else if (Character.isHighSurrogate(c)) {
				if (i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
					n += 4;
					i++;
				} else {
					n += 1;
				}
			} else if (Character.isLowSurrogate(c)) {
				n += 1;
			} else {
				n += 3;
			}
		}
		return n;
	}

	/**
	 * {@code Long.toString(v).length()} と同じ値を、文字列を作らずに返す。
	 */
	public static int decimalLength(long v) {
		if (v < 0) {
			if (v == Long.MIN_VALUE) return 20;
			return 1 + decimalLength(-v);
		}
		long p = 10;
		for (int digits = 1; digits < 19; digits++) {
			if (v < p) return digits;
			p *= 10;
		}
		return 19;
	}

	/**
	 * @return v が 10, 100, 1000, ... のいずれかなら true。
	 *         非負整数を 1 ずつ増やしていくとき、10 進の桁数が増えるのはちょうどこのとき。
	 */
	public static boolean isPowerOfTen(long v) {
		if (v < 10) return false;
		while (v % 10 == 0) {
			v /= 10;
		}
		return v == 1;
	}
}

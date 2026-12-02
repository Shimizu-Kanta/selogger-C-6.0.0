package selogger.logging.util;

import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import org.junit.Assert;
import org.junit.Test;

public class Utf8JsonTest {

	@Test
	public void testDecimalLength() {
		long[] samples = {0, 1, -1, 9, -9, 10, -10, 99, 100, Integer.MAX_VALUE, Integer.MIN_VALUE,
				Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE - 1, Long.MIN_VALUE + 1};
		for (long v: samples) {
			Assert.assertEquals(Long.toString(v), Long.toString(v).length(), Utf8Json.decimalLength(v));
		}
		long p = 1;
		for (int i = 0; i < 19; i++) {
			for (long d = -1; d <= 1; d++) {
				Assert.assertEquals(Long.toString(p + d).length(), Utf8Json.decimalLength(p + d));
				Assert.assertEquals(Long.toString(-(p + d)).length(), Utf8Json.decimalLength(-(p + d)));
			}
			p *= 10;
		}
		Random rnd = new Random(1);
		for (int i = 0; i < 100000; i++) {
			long v = rnd.nextLong() >> rnd.nextInt(64);
			Assert.assertEquals(Long.toString(v).length(), Utf8Json.decimalLength(v));
		}
	}

	@Test
	public void testIsPowerOfTen() {
		for (long v = 0; v <= 200000; v++) {
			boolean expected = v >= 10 && Long.toString(v).matches("10+");
			Assert.assertEquals(Long.toString(v), expected, Utf8Json.isPowerOfTen(v));
		}
		Assert.assertTrue(Utf8Json.isPowerOfTen(1000000000000000000L));
	}

	private static int writtenLength(String s) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8)) {
			w.write(s);
		}
		return out.size();
	}

	@Test
	public void testUtf8LengthMatchesWriter() throws Exception {
		String[] samples = {"", "abc", "é", "日本語", "😀", "\uD800", "\uDC00", "a\uD800", "\uDC00\uD800",
				"\uD800𐀀", "x😀y􏿿z", "\u007F\u0080߿ࠀ￿"};
		for (String s: samples) {
			Assert.assertEquals(s, writtenLength(s), Utf8Json.utf8Length(s));
		}
		Random rnd = new Random(2);
		for (int i = 0; i < 2000; i++) {
			StringBuilder sb = new StringBuilder();
			int len = rnd.nextInt(20);
			for (int j = 0; j < len; j++) {
				int r = rnd.nextInt(5);
				if (r == 0) sb.append((char)rnd.nextInt(0x80));
				else if (r == 1) sb.append((char)(0xD800 + rnd.nextInt(0x800))); // サロゲート
				else sb.append((char)rnd.nextInt(0x10000));
			}
			String s = sb.toString();
			Assert.assertEquals(writtenLength(s), Utf8Json.utf8Length(s));
		}
	}

	@Test
	public void testEscapingMatchesJsonBuffer() {
		String[] samples = {"plain", "quote\"", "back\\slash", "new\nline", "ctrl\u0001\u001f", "<init>", "日本語", "tab\t"};
		for (String s: samples) {
			JsonBuffer jb = new JsonBuffer();
			jb.writeEscapedStringField("k", s);
			StringBuilder sb = new StringBuilder("\"k\":");
			Utf8Json.appendQuoted(sb, s);
			Assert.assertEquals(jb.toString(), sb.toString());
		}
		StringBuilder sb = new StringBuilder();
		Utf8Json.appendEscaped(sb, "<init> 日本語");
		Assert.assertEquals("no HTML escaping and no \\u escaping of non-ASCII", "<init> 日本語", sb.toString());
	}
}

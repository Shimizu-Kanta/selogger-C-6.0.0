package selogger.logging.io;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.junit.Assert;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import selogger.EventType;
import selogger.logging.IErrorLogger;
import selogger.logging.IEventLogger;
import selogger.weaver.ClassInfo;
import selogger.weaver.DataInfo;
import selogger.weaver.LogLevel;
import selogger.weaver.MethodInfo;
import selogger.weaver.method.Descriptor;
import selogger.weaver.method.InstructionAttributes;

/**
 * 容量制御モード（promet-byte）のテストで共通に使う、DataInfo の用意・イベントの発生・出力の検証。
 */
class ByteCapacityTestSupport {

	static final Descriptor[] TYPES = {
		Descriptor.Void, Descriptor.Boolean, Descriptor.Byte, Descriptor.Char, Descriptor.Short,
		Descriptor.Integer, Descriptor.Long, Descriptor.Float, Descriptor.Double, Descriptor.Object
	};

	static final ObjectMapper MAPPER = new ObjectMapper(JsonFactory.builder()
			.enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS).build());

	/**
	 * 複数のメソッドとイベント種類からなる DataInfo の一覧を作る。dataId は 0 からの連番。
	 *
	 * @param asciiOnly true なら loadedFrom や属性値に ASCII 以外・エスケープが必要な文字を入れない
	 *                  （promet の出力と比べるテスト用。promet はこれらをエスケープせず、OS の既定文字コードで書くため）
	 */
	static List<DataInfo> createDataInfos(int methods, int kindsPerMethod, boolean asciiOnly) {
		List<DataInfo> infos = new ArrayList<>();
		String container = asciiOnly ? "file:/C:/work/classes/" : "file:/C:/作業/クラス/";
		int dataId = 0;
		for (int m = 0; m < methods; m++) {
			int classId = m / 3;
			ClassInfo c = new ClassInfo(classId, container, "pkg/Cls" + classId, "pkg.Cls" + classId,
					LogLevel.Normal, "0101", "#id", null);
			MethodInfo mi = new MethodInfo(classId, m, "pkg/Cls" + classId, (m % 4 == 0) ? "<init>" : "method" + m,
					"(ILjava/lang/String;)V", 0, "Cls" + classId + ".java", "0123456789abcdef", null, null);
			for (int k = 0; k < kindsPerMethod; k++) {
				Descriptor desc = TYPES[(m * kindsPerMethod + k) % TYPES.length];
				EventType type = (desc == Descriptor.Void) ? EventType.METHOD_ENTRY : EventType.LOCAL_LOAD;
				InstructionAttributes attr = null;
				if (k % 3 == 1) {
					attr = InstructionAttributes.of("name", asciiOnly ? "local" + k : "変数\"" + k).and("index", k);
				} else if (k % 3 == 2) {
					attr = InstructionAttributes.of("methodtype", "normal");
				}
				DataInfo d = new DataInfo(classId, m, dataId, 10 + k, k * 2, type, desc, attr);
				d.setMethodInfo(mi);
				d.setClassInfo(c);
				infos.add(d);
				dataId++;
			}
		}
		return infos;
	}

	/**
	 * オブジェクト値の候補。null、各種文字列（エスケープが必要なもの、非ASCII、絵文字、対になっていないサロゲート）、
	 * 文字列以外のオブジェクトを含む。
	 *
	 * @param asciiOnly true なら非ASCII文字を含む文字列を入れない
	 */
	static Object[] createObjectPool(boolean asciiOnly, Random rnd) {
		List<Object> pool = new ArrayList<>();
		pool.add(null);
		pool.add("");
		pool.add("abc");
		pool.add("quote\"backslash\\newline\ntab\tctrl\u0001end");
		pool.add("<init> & </script>");
		if (!asciiOnly) {
			pool.add("日本語の文字列");
			pool.add("emoji \uD83D\uDE00 pair");
			pool.add("lone high \uD800 surrogate");
			pool.add("lone low \uDC00 surrogate");
			pool.add("ends with high \uD800");
			pool.add("é ü ß");
		}
		StringBuilder longString = new StringBuilder();
		for (int i = 0; i < 300; i++) longString.append((char)('a' + (i % 26)));
		pool.add(longString.toString());
		for (int i = 0; i < 10; i++) {
			pool.add(new Object());
			pool.add(new int[i]);
			pool.add(Integer.valueOf(1000 + i));
			pool.add("s" + i + "-" + rnd.nextInt(1000));
		}
		pool.add(new IllegalStateException("message with \"quotes\""));
		return pool.toArray();
	}

	/**
	 * DataInfo の値の型に合わせて、ランダムな値のイベントを1件記録する。
	 */
	static void fire(IEventLogger log, DataInfo d, Random rnd, Object[] pool) {
		int id = d.getDataId();
		switch (d.getValueDesc()) {
		case Void: log.recordEvent(id, 0); break;
		case Boolean: log.recordEvent(id, rnd.nextBoolean()); break;
		case Byte: log.recordEvent(id, (byte)rnd.nextInt()); break;
		case Char: log.recordEvent(id, (char)rnd.nextInt(0x10000)); break;
		case Short: log.recordEvent(id, (short)rnd.nextInt()); break;
		case Integer: log.recordEvent(id, rnd.nextBoolean() ? rnd.nextInt(10) : rnd.nextInt()); break;
		case Long: log.recordEvent(id, rnd.nextBoolean() ? (long)rnd.nextInt(100) : rnd.nextLong()); break;
		case Float: {
			int r = rnd.nextInt(20);
			float v = (r == 0) ? Float.NaN : (r == 1) ? Float.NEGATIVE_INFINITY : (r == 2) ? -0.0f : rnd.nextFloat() * 1e6f;
			log.recordEvent(id, v);
			break;
		}
		case Double: {
			int r = rnd.nextInt(20);
			double v = (r == 0) ? Double.NaN : (r == 1) ? Double.MIN_VALUE : (r == 2) ? 1e300 : rnd.nextDouble() * 1e-3;
			log.recordEvent(id, v);
			break;
		}
		default: log.recordEvent(id, pool[rnd.nextInt(pool.length)]); break;
		}
	}

	static ByteCapacityLogger newLogger(File f, long capacity, boolean compressMethods, boolean compressObjects,
			boolean keepLatest, ProposedMethodLogger.PrometObjectRecordingStrategy keepObject, IErrorLogger err) {
		return new ByteCapacityLogger(f, capacity, 80, compressMethods, compressObjects, keepLatest, keepObject, err);
	}

	static JsonNode readJson(File f) throws Exception {
		return MAPPER.readTree(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
	}

	/** メッセージを溜めるだけの IErrorLogger */
	static class CapturingErrorLogger implements IErrorLogger {
		final List<String> messages = new ArrayList<>();

		@Override
		public void log(Throwable t) {
			messages.add(t.toString());
		}

		@Override
		public void log(String msg) {
			messages.add(msg);
		}

		@Override
		public void close() {
		}

		int count(String substring) {
			int n = 0;
			for (String m: messages) if (m.contains(substring)) n++;
			return n;
		}
	}

	/**
	 * 出力の整合性を確かめる。
	 * <ul>
	 * <li>ヘッダ（format / version / capacity / compress）と、圧縮フラグに応じた一覧の有無</li>
	 * <li>m がすべて methods に、value の id がすべて objects に存在する。objects に参照されない行がない</li>
	 * <li>freq ≧ record、value / seqnum / thread の長さが record と一致、record = 0 なら配列を書かない</li>
	 * <li>seqnum の重複がない。各イベント種類の中では seqnum が昇順（古い順）</li>
	 * </ul>
	 */
	static void validate(JsonNode root, long capacity, boolean compressMethods, boolean compressObjects) {
		Assert.assertEquals(ByteCapacityLogger.FORMAT_NAME, root.get("format").asText());
		Assert.assertEquals(ByteCapacityLogger.FORMAT_VERSION, root.get("version").asInt());
		Assert.assertEquals(capacity, root.get("capacity").asLong());
		Assert.assertEquals(compressMethods, root.get("compress").get("methods").asBoolean());
		Assert.assertEquals(compressObjects, root.get("compress").get("objects").asBoolean());
		Assert.assertEquals(compressMethods, root.has("methods"));
		Assert.assertEquals(compressObjects, root.has("objects"));

		List<String> keys = new ArrayList<>();
		for (Iterator<String> it = root.fieldNames(); it.hasNext();) keys.add(it.next());
		int iEvents = keys.indexOf("events");
		Assert.assertEquals("events must be the last list", keys.size() - 1, iEvents);
		if (compressMethods && compressObjects) {
			Assert.assertTrue("methods must come before objects", keys.indexOf("methods") < keys.indexOf("objects"));
		}

		Set<Long> methodIds = new HashSet<>();
		if (compressMethods) {
			for (JsonNode m: root.get("methods")) {
				Assert.assertTrue("duplicated method id", methodIds.add(m.get("id").asLong()));
				for (String k: new String[] {"loadedFrom", "filename", "cname", "mname", "mdesc", "mhash"}) {
					Assert.assertTrue(m.has(k));
				}
			}
		}
		Map<Long, JsonNode> objects = new HashMap<>();
		if (compressObjects) {
			for (JsonNode o: root.get("objects")) {
				long id = o.get("id").asLong();
				Assert.assertTrue("object ids are positive", id >= 1);
				Assert.assertNull("duplicated object id", objects.put(id, o));
				Assert.assertTrue(o.has("type"));
			}
		}

		Set<Long> referencedMethods = new HashSet<>();
		Set<Long> referencedObjects = new HashSet<>();
		Set<Long> seqnums = new HashSet<>();
		for (JsonNode e: root.get("events")) {
			if (compressMethods) {
				Assert.assertTrue(e.has("m"));
				Assert.assertFalse(e.has("loadedFrom"));
				long m = e.get("m").asLong();
				Assert.assertTrue("m refers to an unknown method", methodIds.contains(m));
				referencedMethods.add(m);
			} else {
				Assert.assertFalse(e.has("m"));
				Assert.assertTrue(e.has("loadedFrom"));
			}
			long freq = e.get("freq").asLong();
			int record = e.get("record").asInt();
			Assert.assertTrue("freq >= record", freq >= record);
			Assert.assertTrue(record >= 0);
			if (record == 0) {
				Assert.assertFalse(e.has("value"));
				Assert.assertFalse(e.has("seqnum"));
				Assert.assertFalse(e.has("thread"));
				continue;
			}
			Assert.assertEquals(record, e.get("value").size());
			Assert.assertEquals(record, e.get("seqnum").size());
			Assert.assertEquals(record, e.get("thread").size());
			long prev = -1;
			for (JsonNode s: e.get("seqnum")) {
				long v = s.asLong();
				Assert.assertTrue("seqnum must be unique", seqnums.add(v));
				Assert.assertTrue("seqnums in an event kind must be in ascending order", v > prev);
				prev = v;
			}
			if (compressObjects && "java.lang.Object".equals(e.get("valuetype").asText())) {
				for (JsonNode v: e.get("value")) {
					if (v.isNull()) continue;
					Assert.assertTrue("object values must be ids", v.isIntegralNumber());
					Assert.assertTrue("value refers to an unknown object", objects.containsKey(v.asLong()));
					referencedObjects.add(v.asLong());
				}
			}
		}
		if (compressMethods) {
			Assert.assertEquals("methods must contain only referenced methods", methodIds, referencedMethods);
		}
		if (compressObjects) {
			Assert.assertEquals("objects must contain only referenced objects", objects.keySet(), referencedObjects);
		}
	}

	/** 全イベント種類の record の合計 */
	static long sumRecord(JsonNode root) {
		long sum = 0;
		for (JsonNode e: root.get("events")) sum += e.get("record").asLong();
		return sum;
	}

	/** 全イベント種類の freq の合計 */
	static long sumFreq(JsonNode root) {
		long sum = 0;
		for (JsonNode e: root.get("events")) sum += e.get("freq").asLong();
		return sum;
	}
}

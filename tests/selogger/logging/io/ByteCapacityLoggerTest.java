package selogger.logging.io;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import selogger.logging.io.ByteCapacityTestSupport.CapturingErrorLogger;
import selogger.logging.io.ProposedMethodLogger.PrometObjectRecordingStrategy;
import selogger.logging.util.ThreadId;
import selogger.weaver.DataInfo;

/**
 * 容量制御モード（promet-byte）のロガーのテスト。
 */
public class ByteCapacityLoggerTest {

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	/**
	 * LatestEventLoggerTest は「メインスレッドの ThreadId が 0」であることを前提にしている。
	 * このクラスの testConcurrentRecording が先に走ると、作業スレッドが先に 0 番から id を取ってしまうので、
	 * スレッドを作る前にメインスレッドの id を確保しておく。
	 */
	@BeforeClass
	public static void reserveMainThreadId() {
		ThreadId.get();
	}

	private static final boolean[][] COMBINATIONS = {
		{true, true}, {true, false}, {false, true}, {false, false}
	};

	private static String label(boolean m, boolean o) {
		return "methods=" + m + ",objects=" + o;
	}

	/**
	 * イベントを number 件記録する。記録のたびに、追跡している使用量が容量以下であることを確かめる
	 * （固定費だけで容量を超えた場合を除く）。
	 */
	private void recordRandom(ByteCapacityLogger log, List<DataInfo> infos, int number, long seed, Object[] pool) {
		Random rnd = new Random(seed);
		for (int i = 0; i < number; i++) {
			// 一部のイベント種類に偏らせる（頻度の差があるほうが削減の挙動を確かめられる）
			int idx = rnd.nextInt(4) == 0 ? rnd.nextInt(infos.size()) : rnd.nextInt(Math.max(1, infos.size() / 4));
			ByteCapacityTestSupport.fire(log, infos.get(idx), rnd, pool);
			if (!log.isFixedOverflow()) {
				Assert.assertTrue("tracked usage must not exceed the capacity after each event",
						log.getTrackedBytes() <= log.getCapacity());
			}
		}
	}

	@Test
	public void testNoReductionTrackedSizeEqualsActualSize() throws Exception {
		List<DataInfo> infos = ByteCapacityTestSupport.createDataInfos(12, 10, false);
		for (boolean[] c: COMBINATIONS) {
			Object[] pool = ByteCapacityTestSupport.createObjectPool(false, new Random(1));
			File f = folder.newFile("noreduce-" + c[0] + "-" + c[1] + ".json");
			ByteCapacityLogger log = ByteCapacityTestSupport.newLogger(f, 100_000_000L, c[0], c[1], true,
					PrometObjectRecordingStrategy.Strong, null);
			log.onCreated(infos);
			recordRandom(log, infos, 5000, 7, pool);
			log.close();

			Assert.assertEquals(label(c[0], c[1]), 0, log.getTrimCount());
			Assert.assertEquals(label(c[0], c[1]), f.length(), log.getLastWrittenBytes());
			Assert.assertEquals(label(c[0], c[1]) + ": tracked size must equal the actual file size",
					log.getLastWrittenBytes(), log.getLastTrackedBytes());
			JsonNode root = ByteCapacityTestSupport.readJson(f);
			ByteCapacityTestSupport.validate(root, 100_000_000L, c[0], c[1]);
			Assert.assertEquals(5000L, ByteCapacityTestSupport.sumFreq(root));
			Assert.assertEquals(5000L, ByteCapacityTestSupport.sumRecord(root));
		}
	}

	@Test
	public void testCapacityIsRespectedForAllCombinations() throws Exception {
		List<DataInfo> infos = ByteCapacityTestSupport.createDataInfos(8, 6, false);
		long[] capacities = {40_000, 80_000, 200_000};
		for (boolean[] c: COMBINATIONS) {
			for (long capacity: capacities) {
				for (long seed = 1; seed <= 3; seed++) {
					for (boolean keepLatest: new boolean[] {true, false}) {
						String name = label(c[0], c[1]) + ",B=" + capacity + ",seed=" + seed + ",keepLatest=" + keepLatest;
						Object[] pool = ByteCapacityTestSupport.createObjectPool(false, new Random(seed));
						File f = folder.newFile("cap-" + c[0] + c[1] + "-" + capacity + "-" + seed + "-" + keepLatest + ".json");
						ByteCapacityLogger log = ByteCapacityTestSupport.newLogger(f, capacity, c[0], c[1], keepLatest,
								PrometObjectRecordingStrategy.Strong, null);
						log.onCreated(infos);
						recordRandom(log, infos, 20000, seed, pool);
						log.close();

						Assert.assertFalse(name, log.isFixedOverflow());
						Assert.assertTrue(name + ": reduction should happen", log.getTrimCount() > 0);
						Assert.assertTrue(name + ": output must not exceed the capacity", f.length() <= capacity);
						Assert.assertEquals(name + ": tracked size must equal the actual file size",
								f.length(), log.getLastTrackedBytes());
						JsonNode root = ByteCapacityTestSupport.readJson(f);
						ByteCapacityTestSupport.validate(root, capacity, c[0], c[1]);
						Assert.assertEquals(name, 20000L, ByteCapacityTestSupport.sumFreq(root));
						Assert.assertTrue(name, ByteCapacityTestSupport.sumRecord(root) < 20000L);
					}
				}
			}
		}
	}

	/**
	 * 小さいイベントが多い種類と、大きなイベント1件だけの種類が混ざる場合。
	 * c だけで制御すると大きなイベントの種類は1件も残らないが、最新1件保持が容量に収まるなら残る。
	 */
	@Test
	public void testKeepLatestKeepsAnEventOfEveryKindWhenItFits() throws Exception {
		// Integer のイベント種類が 20 個できる（c は予算のおよそ 1/20 になり、大きなイベントより小さくなる）
		List<DataInfo> infos = ByteCapacityTestSupport.createDataInfos(20, 10, true);
		// 値の型が Object のイベント種類を1つ選ぶ
		DataInfo big = null;
		List<DataInfo> ints = new ArrayList<>();
		for (DataInfo d: infos) {
			if (d.getValueDesc() == selogger.weaver.method.Descriptor.Object && big == null) big = d;
			if (d.getValueDesc() == selogger.weaver.method.Descriptor.Integer) ints.add(d);
		}
		Assert.assertNotNull(big);
		StringBuilder s = new StringBuilder();
		for (int i = 0; i < 400; i++) s.append('x');
		String bigString = s.toString();

		// 固定費を測る（容量を十分に取ったロガーに同じ種類を1件ずつ記録する）
		ByteCapacityLogger probe = ByteCapacityTestSupport.newLogger(folder.newFile("probe.json"), 100_000_000L,
				true, false, true, PrometObjectRecordingStrategy.Strong, null);
		probe.onCreated(infos);
		probe.recordEvent(big.getDataId(), bigString);
		for (DataInfo d: ints) probe.recordEvent(d.getDataId(), 1);
		long fixed = probe.getFixedBytes();

		for (boolean keepLatest: new boolean[] {true, false}) {
			File f = folder.newFile("keeplatest-" + keepLatest + ".json");
			long capacity = fixed + 2500;
			ByteCapacityLogger log = ByteCapacityTestSupport.newLogger(f, capacity, true, false, keepLatest,
					PrometObjectRecordingStrategy.Strong, null);
			log.onCreated(infos);
			log.recordEvent(big.getDataId(), bigString);
			for (int i = 0; i < 5000; i++) {
				log.recordEvent(ints.get(i % ints.size()).getDataId(), i);
			}
			log.close();
			Assert.assertTrue(log.getTrimCount() > 0);
			Assert.assertTrue(f.length() <= capacity);

			JsonNode root = ByteCapacityTestSupport.readJson(f);
			ByteCapacityTestSupport.validate(root, capacity, true, false);
			int bigRecord = -1;
			for (JsonNode e: root.get("events")) {
				if (e.get("line").asInt() == big.getLine() && e.get("inst").asInt() == big.getInstructionIndex()
						&& e.get("m").asInt() == big.getMethodId()) {
					bigRecord = e.get("record").asInt();
					Assert.assertEquals(1, e.get("freq").asInt());
				}
				if (keepLatest) {
					Assert.assertTrue("every kind keeps at least one event", e.get("record").asInt() >= 1);
				}
			}
			if (keepLatest) {
				Assert.assertTrue(log.isLastTrimKeptLatest());
				Assert.assertEquals(1, bigRecord);
			} else {
				Assert.assertFalse(log.isLastTrimKeptLatest());
				Assert.assertEquals("c alone drops the large event", 0, bigRecord);
			}
		}
	}

	@Test
	public void testFixedCostOverflowKeepsOnlyFrequencies() throws Exception {
		List<DataInfo> infos = ByteCapacityTestSupport.createDataInfos(6, 5, false);
		for (boolean[] c: COMBINATIONS) {
			CapturingErrorLogger err = new CapturingErrorLogger();
			File f = folder.newFile("overflow-" + c[0] + "-" + c[1] + ".json");
			long capacity = 1000;
			ByteCapacityLogger log = ByteCapacityTestSupport.newLogger(f, capacity, c[0], c[1], true,
					PrometObjectRecordingStrategy.Strong, err);
			log.onCreated(infos);
			Object[] pool = ByteCapacityTestSupport.createObjectPool(false, new Random(3));
			Random rnd = new Random(3);
			for (int i = 0; i < 3000; i++) {
				ByteCapacityTestSupport.fire(log, infos.get(i % infos.size()), rnd, pool);
			}
			log.close();

			Assert.assertTrue(label(c[0], c[1]), log.isFixedOverflow());
			Assert.assertEquals("the warning is reported once", 1, err.count("WARNING: the fixed cost alone"));
			Assert.assertTrue(f.length() > capacity);
			Assert.assertEquals(f.length(), log.getLastTrackedBytes());
			JsonNode root = ByteCapacityTestSupport.readJson(f);
			ByteCapacityTestSupport.validate(root, capacity, c[0], c[1]);
			Assert.assertEquals(3000L, ByteCapacityTestSupport.sumFreq(root));
			Assert.assertEquals(0L, ByteCapacityTestSupport.sumRecord(root));
			Assert.assertEquals(infos.size(), root.get("events").size());
		}
	}

	/**
	 * 両方 OFF で削減が起きない場合、events の各行は promet（L が十分大きい場合）とバイト単位で一致する。
	 */
	@Test
	public void testBothOffMatchesPrometWithoutReduction() throws Exception {
		List<DataInfo> infos = ByteCapacityTestSupport.createDataInfos(10, 10, true);
		Object[] pool = ByteCapacityTestSupport.createObjectPool(true, new Random(5));

		File prometFile = folder.newFile("promet.json");
		ProposedMethodLogger promet = new ProposedMethodLogger(prometFile, 1_000_000, 80, false,
				PrometObjectRecordingStrategy.Strong, true, null);
		promet.onCreated(infos);
		File byteFile = folder.newFile("byte.json");
		ByteCapacityLogger bytes = ByteCapacityTestSupport.newLogger(byteFile, 100_000_000L, false, false, true,
				PrometObjectRecordingStrategy.Strong, null);
		bytes.onCreated(infos);

		// promet の seqnum は static なので、比較のために 0 から始め直す
		Field f = ProposedMethodLogger.class.getDeclaredField("seqnum");
		f.setAccessible(true);
		((AtomicLong)f.get(null)).set(0);

		Random r1 = new Random(11);
		Random r2 = new Random(11);
		for (int i = 0; i < 4000; i++) {
			int idx = r1.nextInt(infos.size());
			r2.nextInt(infos.size());
			ByteCapacityTestSupport.fire(promet, infos.get(idx), r1, pool);
			ByteCapacityTestSupport.fire(bytes, infos.get(idx), r2, pool);
		}
		promet.close();
		bytes.close();
		Assert.assertEquals(0, bytes.getTrimCount());

		// promet は OS の既定文字コードで書く。ASCII だけのデータなので UTF-8 として読んでも同じ。
		String prometText = new String(Files.readAllBytes(prometFile.toPath()), Charset.defaultCharset());
		String byteText = new String(Files.readAllBytes(byteFile.toPath()), StandardCharsets.UTF_8);
		String marker = "\"events\": [\n";
		String prometEvents = prometText.substring(prometText.indexOf(marker));
		String byteEvents = byteText.substring(byteText.indexOf(marker));
		Assert.assertEquals(prometEvents, byteEvents);
		Assert.assertEquals(byteFile.length(), bytes.getLastTrackedBytes());
	}

	/**
	 * 削減が起きない場合、両方 ON の出力を methods / objects から展開すると、両方 OFF の出力と同じ内容になる
	 * （オブジェクトの id は振り方が違うので、型名と文字列で比べる）。
	 */
	@Test
	public void testCompressedOutputExpandsToUncompressedOutput() throws Exception {
		List<DataInfo> infos = ByteCapacityTestSupport.createDataInfos(10, 10, false);
		Object[] pool = ByteCapacityTestSupport.createObjectPool(false, new Random(9));
		File onFile = folder.newFile("on.json");
		File offFile = folder.newFile("off.json");
		ByteCapacityLogger on = ByteCapacityTestSupport.newLogger(onFile, 100_000_000L, true, true, true,
				PrometObjectRecordingStrategy.Strong, null);
		ByteCapacityLogger off = ByteCapacityTestSupport.newLogger(offFile, 100_000_000L, false, false, true,
				PrometObjectRecordingStrategy.Strong, null);
		on.onCreated(infos);
		off.onCreated(infos);
		Random r1 = new Random(13);
		Random r2 = new Random(13);
		for (int i = 0; i < 4000; i++) {
			int idx = r1.nextInt(infos.size());
			r2.nextInt(infos.size());
			ByteCapacityTestSupport.fire(on, infos.get(idx), r1, pool);
			ByteCapacityTestSupport.fire(off, infos.get(idx), r2, pool);
		}
		on.close();
		off.close();

		JsonNode onRoot = ByteCapacityTestSupport.readJson(onFile);
		JsonNode offRoot = ByteCapacityTestSupport.readJson(offFile);
		JsonNode expanded = expand(onRoot);
		JsonNode offEvents = stripObjectIds(offRoot.get("events"));
		Assert.assertEquals(offEvents, expanded);
	}

	/** 両方 ON の events を、メソッド情報とオブジェクトの型名・文字列を埋め込んだ形に展開する */
	private static JsonNode expand(JsonNode root) {
		Map<Long, JsonNode> methods = new java.util.HashMap<>();
		for (JsonNode m: root.get("methods")) methods.put(m.get("id").asLong(), m);
		Map<Long, JsonNode> objects = new java.util.HashMap<>();
		for (JsonNode o: root.get("objects")) objects.put(o.get("id").asLong(), o);

		ArrayNode result = ByteCapacityTestSupport.MAPPER.createArrayNode();
		for (JsonNode e: root.get("events")) {
			ObjectNode n = ByteCapacityTestSupport.MAPPER.createObjectNode();
			JsonNode m = methods.get(e.get("m").asLong());
			for (String k: new String[] {"loadedFrom", "filename", "cname", "mname", "mdesc", "mhash"}) {
				n.set(k, m.get(k));
			}
			for (Iterator<Map.Entry<String, JsonNode>> it = e.fields(); it.hasNext();) {
				Map.Entry<String, JsonNode> f = it.next();
				if (f.getKey().equals("m")) continue;
				if (f.getKey().equals("value") && "java.lang.Object".equals(e.get("valuetype").asText())) {
					ArrayNode values = n.putArray("value");
					for (JsonNode v: f.getValue()) {
						if (v.isNull()) {
							values.addNull();
						} else {
							ObjectNode o = ((ObjectNode)objects.get(v.asLong()).deepCopy());
							o.remove("id");
							values.add(o);
						}
					}
				} else {
					n.set(f.getKey(), f.getValue());
				}
			}
			result.add(n);
		}
		return result;
	}

	/** オブジェクト値から id を取り除く（id は形式ごとに振り方が違うため） */
	private static JsonNode stripObjectIds(JsonNode events) {
		ArrayNode result = ByteCapacityTestSupport.MAPPER.createArrayNode();
		for (JsonNode e: events) {
			ObjectNode n = (ObjectNode)e.deepCopy();
			if (n.has("value") && "java.lang.Object".equals(n.get("valuetype").asText())) {
				for (JsonNode v: n.get("value")) {
					if (v.isObject()) ((ObjectNode)v).remove("id");
				}
			}
			result.add(n);
		}
		return result;
	}

	@Test
	public void testPartialSaveResetsUsage() throws Exception {
		List<DataInfo> infos = ByteCapacityTestSupport.createDataInfos(6, 6, false);
		Object[] pool = ByteCapacityTestSupport.createObjectPool(false, new Random(21));
		for (boolean[] c: COMBINATIONS) {
			File f = folder.newFile("partial-" + c[0] + "-" + c[1] + ".json");
			long capacity = 30_000;
			ByteCapacityLogger log = ByteCapacityTestSupport.newLogger(f, capacity, c[0], c[1], true,
					PrometObjectRecordingStrategy.Strong, null);
			log.onCreated(infos);
			for (int round = 1; round <= 3; round++) {
				recordRandom(log, infos, 3000, round, pool);
				log.save(true);
				File part = new File(f.getAbsolutePath() + "." + round + ".json");
				Assert.assertTrue(part.length() <= capacity);
				Assert.assertEquals(part.length(), log.getLastTrackedBytes());
				JsonNode root = ByteCapacityTestSupport.readJson(part);
				ByteCapacityTestSupport.validate(root, capacity, c[0], c[1]);
				Assert.assertEquals("each partial trace counts only its own interval", 3000L, ByteCapacityTestSupport.sumFreq(root));
			}
		}
	}

	@Test
	public void testObjectStrategiesWithoutObjectCompression() throws Exception {
		List<DataInfo> infos = ByteCapacityTestSupport.createDataInfos(6, 10, false);
		for (PrometObjectRecordingStrategy s: PrometObjectRecordingStrategy.values()) {
			Object[] pool = ByteCapacityTestSupport.createObjectPool(false, new Random(4));
			File f = folder.newFile("strategy-" + s + ".json");
			long capacity = 50_000;
			ByteCapacityLogger log = ByteCapacityTestSupport.newLogger(f, capacity, true, false, true, s, null);
			log.onCreated(infos);
			recordRandom(log, infos, 10000, 4, pool);
			log.close();
			Assert.assertTrue(s.toString(), f.length() <= capacity);
			if (s == PrometObjectRecordingStrategy.Weak) {
				// GC されたオブジェクトは {"id":"<GC>"} と短く書かれるので、実サイズは追跡値以下
				Assert.assertTrue(f.length() <= log.getLastTrackedBytes());
			} else {
				Assert.assertEquals(s.toString(), f.length(), log.getLastTrackedBytes());
			}
			ByteCapacityTestSupport.validate(ByteCapacityTestSupport.readJson(f), capacity, true, false);
		}
	}

	@Test
	public void testConcurrentRecording() throws Exception {
		final List<DataInfo> infos = ByteCapacityTestSupport.createDataInfos(8, 8, false);
		for (boolean[] c: COMBINATIONS) {
			File f = folder.newFile("threads-" + c[0] + "-" + c[1] + ".json");
			long capacity = 60_000;
			final ByteCapacityLogger log = ByteCapacityTestSupport.newLogger(f, capacity, c[0], c[1], true,
					PrometObjectRecordingStrategy.Strong, null);
			log.onCreated(infos);
			Thread[] threads = new Thread[4];
			for (int t = 0; t < threads.length; t++) {
				final long seed = t + 100;
				threads[t] = new Thread(new Runnable() {
					@Override
					public void run() {
						Random rnd = new Random(seed);
						Object[] pool = ByteCapacityTestSupport.createObjectPool(false, rnd);
						for (int i = 0; i < 5000; i++) {
							ByteCapacityTestSupport.fire(log, infos.get(rnd.nextInt(infos.size())), rnd, pool);
						}
					}
				});
				threads[t].start();
			}
			for (Thread t: threads) t.join();
			log.close();

			Assert.assertTrue(f.length() <= capacity);
			Assert.assertEquals(f.length(), log.getLastTrackedBytes());
			JsonNode root = ByteCapacityTestSupport.readJson(f);
			ByteCapacityTestSupport.validate(root, capacity, c[0], c[1]);
			Assert.assertEquals(20000L, ByteCapacityTestSupport.sumFreq(root));
		}
	}

	@Test
	public void testOutputIsUtf8WithoutHtmlEscaping() throws Exception {
		List<DataInfo> infos = ByteCapacityTestSupport.createDataInfos(4, 10, false);
		DataInfo objectKind = null;
		for (DataInfo d: infos) {
			if (d.getValueDesc() == selogger.weaver.method.Descriptor.Object) { objectKind = d; break; }
		}
		for (boolean[] c: COMBINATIONS) {
			File f = folder.newFile("utf8-" + c[0] + "-" + c[1] + ".json");
			ByteCapacityLogger log = ByteCapacityTestSupport.newLogger(f, 1_000_000L, c[0], c[1], true,
					PrometObjectRecordingStrategy.Strong, null);
			log.onCreated(infos);
			log.recordEvent(objectKind.getDataId(), "日本語 <init>");
			log.close();
			String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
			Assert.assertTrue(text.contains("<init>"));
			Assert.assertFalse(text.contains("\\u003c"));
			Assert.assertTrue(text.contains("日本語 <init>"));
			Assert.assertTrue(text.contains("作業"));
			Assert.assertEquals(f.length(), log.getLastTrackedBytes());
		}
	}
}

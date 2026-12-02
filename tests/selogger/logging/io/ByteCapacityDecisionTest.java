package selogger.logging.io;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Random;

import org.junit.Assert;
import org.junit.Test;

import selogger.logging.io.ByteCapacityObjects.Entry;

/**
 * 共通上限 c の決定（{@link ByteCapacityLogger#decideCap}）を、全候補を調べる素朴な実装と比べる。
 */
public class ByteCapacityDecisionTest {

	/** テスト側で覚えておく、buffer 内の1イベント（古い順） */
	private static final class Ev {
		final int bytes;
		final Entry entry;

		Ev(int bytes, Entry entry) {
			this.bytes = bytes;
			this.entry = entry;
		}
	}

	/** 最新側から累積バイト数が c 以下になる件数。keepLatest なら最低1件 */
	private static int keptCount(List<Ev> events, long c, boolean keepLatest) {
		long sum = 0;
		int q = 0;
		for (int i = events.size() - 1; i >= 0; i--) {
			sum += events.get(i).bytes;
			if (sum > c) break;
			q++;
		}
		if (keepLatest && q == 0 && !events.isEmpty()) q = 1;
		return q;
	}

	/** c を共通上限にしたときの record + objects のバイト数（素朴な実装） */
	private static long total(List<List<Ev>> buffers, long c, boolean keepLatest) {
		long sum = 0;
		IdentityHashMap<Entry, Boolean> used = new IdentityHashMap<>();
		for (List<Ev> events: buffers) {
			int q = keptCount(events, c, keepLatest);
			for (int i = events.size() - q; i < events.size(); i++) {
				Ev e = events.get(i);
				sum += e.bytes;
				if (e.entry != null) used.put(e.entry, Boolean.TRUE);
			}
		}
		for (Entry e: used.keySet()) sum += e.bytes;
		return sum;
	}

	@Test
	public void testDecisionMatchesBruteForce() {
		Random rnd = new Random(12345);
		for (int trial = 0; trial < 2000; trial++) {
			ByteCapacityObjects objects = new ByteCapacityObjects();
			Object[] pool = new Object[1 + rnd.nextInt(8)];
			for (int i = 0; i < pool.length; i++) {
				StringBuilder s = new StringBuilder();
				int len = rnd.nextInt(60);
				for (int j = 0; j < len; j++) s.append((char)('a' + rnd.nextInt(26)));
				pool[i] = (rnd.nextInt(4) == 0) ? new Object() : s.toString();
			}

			int n = 1 + rnd.nextInt(6);
			List<ByteCapacityBuffer> buffers = new ArrayList<>();
			List<List<Ev>> model = new ArrayList<>();
			for (int b = 0; b < n; b++) {
				boolean entryKind = rnd.nextBoolean();
				ByteCapacityBuffer buf = new ByteCapacityBuffer(entryKind ? ByteCapacityBuffer.ENTRY : ByteCapacityBuffer.INT);
				List<Ev> events = new ArrayList<>();
				int count = 1 + rnd.nextInt(12);
				for (int i = 0; i < count; i++) {
					int bytes = 6 + rnd.nextInt(30);
					if (entryKind) {
						Object o = (rnd.nextInt(6) == 0) ? null : pool[rnd.nextInt(pool.length)];
						Entry e = objects.acquire(o);
						buf.addEntry(e, i, 0, bytes);
						events.add(new Ev(bytes, e));
					} else {
						buf.addInt(i, i, 0, bytes);
						events.add(new Ev(bytes, null));
					}
				}
				buffers.add(buf);
				model.add(events);
			}

			long all = total(model, Long.MAX_VALUE / 4, false);
			long budget = rnd.nextInt((int)all + 10);
			boolean keepLatestOption = rnd.nextBoolean();

			ByteCapacityLogger.CapDecision d = ByteCapacityLogger.decideCap(buffers, objects, budget, keepLatestOption);

			boolean expectedKeep1 = keepLatestOption && total(model, 0, true) <= budget;
			Assert.assertEquals("trial " + trial, expectedKeep1, d.keepLatest);

			long maxTotal = 0;
			for (ByteCapacityBuffer b: buffers) maxTotal = Math.max(maxTotal, b.storedBytes());
			long expectedC = 0;
			for (long c = 0; c <= maxTotal; c++) {
				if (total(model, c, expectedKeep1) <= budget) expectedC = c;
			}
			Assert.assertEquals("trial " + trial, expectedC, d.c);
			Assert.assertTrue(total(model, d.c, d.keepLatest) <= budget);

			for (int b = 0; b < n; b++) {
				Assert.assertEquals("trial " + trial, keptCount(model.get(b), d.c, d.keepLatest), d.keepCount(buffers.get(b)));
			}
		}
	}

	@Test
	public void testDropOldestReleasesObjects() {
		ByteCapacityObjects objects = new ByteCapacityObjects();
		ByteCapacityBuffer buf = new ByteCapacityBuffer(ByteCapacityBuffer.ENTRY);
		String a = "a-string";
		String b = "b-string";
		Entry ea = objects.acquire(a);
		buf.addEntry(ea, 0, 0, 10);
		Entry eb = objects.acquire(b);
		buf.addEntry(eb, 1, 0, 11);
		buf.addEntry(objects.acquire(a), 2, 0, 12);
		Assert.assertEquals(2, objects.liveCount());
		Assert.assertEquals(33, buf.storedBytes());

		// 最古（a）を捨てても、a は 3 件目から参照されているので残る
		Assert.assertEquals(10, buf.dropOldest(1, objects));
		Assert.assertEquals(2, objects.liveCount());
		// b を捨てると b は参照されなくなる
		Assert.assertEquals(11, buf.dropOldest(1, objects));
		Assert.assertEquals(1, objects.liveCount());
		Assert.assertEquals(ea.bytes - ByteCapacityObjects.SEPARATOR_BYTES, objects.exactBytes());
		Assert.assertEquals(12, buf.dropOldest(1, objects));
		Assert.assertEquals(0, objects.liveCount());
		Assert.assertEquals(0, objects.exactBytes());

		// 同じオブジェクトは再び参照されても同じ id になる
		Entry again = objects.acquire(a);
		Assert.assertEquals(ea.id, again.id);
	}

	@Test
	public void testObjectIdsAreIdentityBased() {
		ByteCapacityObjects objects = new ByteCapacityObjects();
		String s1 = new String("same");
		String s2 = new String("same");
		Entry e1 = objects.acquire(s1);
		Entry e2 = objects.acquire(s2);
		Assert.assertNotEquals("equal but distinct objects get different ids", e1.id, e2.id);
		Assert.assertEquals(1L, e1.id);
		Assert.assertEquals(2L, e2.id);
		Assert.assertSame(e1, objects.acquire(s1));
		Assert.assertEquals(2, e1.refCount);
	}

	@Test
	public void testObjectTableGrowsAndShrinks() {
		ByteCapacityObjects objects = new ByteCapacityObjects();
		List<Object> keep = new ArrayList<>();
		List<Entry> entries = new ArrayList<>();
		for (int i = 0; i < 20000; i++) {
			Object o = Integer.toString(i);
			keep.add(o);
			entries.add(objects.acquire(o));
		}
		Assert.assertEquals(20000, objects.liveCount());
		// 半分を参照なしにして、残りが引けることを確かめる（後方シフト削除の確認）
		for (int i = 0; i < 20000; i += 2) objects.release(entries.get(i));
		Assert.assertEquals(10000, objects.liveCount());
		for (int i = 1; i < 20000; i += 2) {
			Assert.assertSame(entries.get(i), objects.acquire(keep.get(i)));
		}
		long sum = 0;
		for (Entry e: objects.liveEntries()) sum += e.bytes;
		Assert.assertEquals(sum - ByteCapacityObjects.SEPARATOR_BYTES, objects.exactBytes());
	}
}

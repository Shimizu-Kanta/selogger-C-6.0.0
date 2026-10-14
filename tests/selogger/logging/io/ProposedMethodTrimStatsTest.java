package selogger.logging.io;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import selogger.logging.io.ProposedMethodLogger.PrometObjectRecordingStrategy;

/**
 * JSON のトップレベルに出力する trim 統計（keepK / trimCount / lastCap）のテスト。
 *
 * <p>L=100, r=80（目標 80 件）で、dataId 1..4 に 5 件ずつ、dataId 0 に残りを入れて
 * 101 件目で 1 回だけ global trim を起こす。保持件数 [5,5,5,5,80] に対し
 * 20 + k &lt;= 80 より共通上限 k は 60 になる。</p>
 */
public class ProposedMethodTrimStatsTest {

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private File trace;

	private ProposedMethodLogger runOneTrim(boolean keepK) throws Exception {
		trace = folder.newFile("trace-" + keepK + ".json");
		ProposedMethodLogger logger = new ProposedMethodLogger(trace, 100, 80, false,
				PrometObjectRecordingStrategy.Strong, true, keepK, false, null);
		for (int d = 1; d <= 4; d++) {
			for (int i = 0; i < 5; i++) logger.recordEvent(d, i);
		}
		for (int i = 0; i < 81; i++) logger.recordEvent(0, i); // 合計 101 件目で trim
		return logger;
	}

	private String readTrace(ProposedMethodLogger logger) throws Exception {
		logger.close();
		return new String(Files.readAllBytes(trace.toPath()), StandardCharsets.UTF_8);
	}

	@Test
	public void testLastCapIsUpdatedEvenWithoutKeepK() throws Exception {
		ProposedMethodLogger logger = runOneTrim(false);
		Assert.assertEquals(1, logger.getTrimCount());
		Assert.assertEquals("lastCap は keepK に関係なく更新される", 60, logger.getLastCap());
		Assert.assertEquals("currentCap は keepK=false では全体容量のまま", 100, logger.getCurrentCap());

		String json = readTrace(logger);
		Assert.assertTrue(json, json.startsWith(
				"{ \"format\":\"promet\", \"keepK\":false, \"trimCount\":1, \"lastCap\":60, \"events\": ["));
	}

	@Test
	public void testLastCapMatchesCurrentCapWithKeepK() throws Exception {
		ProposedMethodLogger logger = runOneTrim(true);
		Assert.assertEquals(1, logger.getTrimCount());
		Assert.assertEquals(60, logger.getLastCap());
		Assert.assertEquals(60, logger.getCurrentCap());

		String json = readTrace(logger);
		Assert.assertTrue(json, json.startsWith(
				"{ \"format\":\"promet\", \"keepK\":true, \"trimCount\":1, \"lastCap\":60, \"events\": ["));
	}

	@Test
	public void testNoTrimReportsZeroAndFullCapacity() throws Exception {
		trace = folder.newFile("trace-notrim.json");
		ProposedMethodLogger logger = new ProposedMethodLogger(trace, 100, 80, false,
				PrometObjectRecordingStrategy.Strong, true, false, false, null);
		for (int i = 0; i < 50; i++) logger.recordEvent(i % 5, i);
		String json = readTrace(logger);
		Assert.assertTrue(json, json.startsWith(
				"{ \"format\":\"promet\", \"keepK\":false, \"trimCount\":0, \"lastCap\":100, \"events\": ["));
	}
}

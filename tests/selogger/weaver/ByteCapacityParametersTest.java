package selogger.weaver;

import org.junit.Assert;
import org.junit.Test;

import selogger.weaver.RuntimeWeaver.Mode;

/**
 * 容量制御モード（format=prometbyte）のオプション解析のテスト。
 */
public class ByteCapacityParametersTest {

	@Test
	public void testParseCapacity() {
		Assert.assertEquals(500000000L, RuntimeWeaverParameters.parseCapacity("500MB"));
		Assert.assertEquals(500000000L, RuntimeWeaverParameters.parseCapacity("500M"));
		Assert.assertEquals(500000000L, RuntimeWeaverParameters.parseCapacity("500000000"));
		Assert.assertEquals(6000000L, RuntimeWeaverParameters.parseCapacity("6m"));
		Assert.assertEquals(10000L, RuntimeWeaverParameters.parseCapacity("10K"));
		Assert.assertEquals(10000L, RuntimeWeaverParameters.parseCapacity("10kb"));
		Assert.assertEquals(1500000000L, RuntimeWeaverParameters.parseCapacity("1.5G"));
		Assert.assertEquals(2000000000L, RuntimeWeaverParameters.parseCapacity(" 2 G "));
		Assert.assertEquals(1000L, RuntimeWeaverParameters.parseCapacity("1.0005K"));
		Assert.assertEquals(123L, RuntimeWeaverParameters.parseCapacity("123B"));
		Assert.assertEquals(-1L, RuntimeWeaverParameters.parseCapacity(""));
		Assert.assertEquals(-1L, RuntimeWeaverParameters.parseCapacity("B"));
		Assert.assertEquals(-1L, RuntimeWeaverParameters.parseCapacity("MB"));
		Assert.assertEquals(-1L, RuntimeWeaverParameters.parseCapacity("abc"));
		Assert.assertEquals(-1L, RuntimeWeaverParameters.parseCapacity("0"));
		Assert.assertEquals(-1L, RuntimeWeaverParameters.parseCapacity("-5M"));
		Assert.assertEquals(-1L, RuntimeWeaverParameters.parseCapacity("0.0001"));
		Assert.assertEquals(-1L, RuntimeWeaverParameters.parseCapacity(null));
	}

	@Test
	public void testDefaults() {
		RuntimeWeaverParameters p = new RuntimeWeaverParameters("format=prometbyte,capacity=500MB");
		Assert.assertEquals(Mode.ByteCapacity, p.getMode());
		Assert.assertEquals(500000000L, p.getCapacity());
		Assert.assertTrue(p.isCompressMethods());
		Assert.assertTrue(p.isCompressObjects());
		Assert.assertTrue(p.isKeepLatest());
		Assert.assertEquals(80, p.getLeaveRate());
	}

	@Test
	public void testOptions() {
		RuntimeWeaverParameters p = new RuntimeWeaverParameters(
				"format=promet-byte,capacity=6M,compressmethods=false,compressobjects=false,keeplatest=false,leaverate=50");
		Assert.assertEquals(Mode.ByteCapacity, p.getMode());
		Assert.assertEquals(6000000L, p.getCapacity());
		Assert.assertFalse(p.isCompressMethods());
		Assert.assertFalse(p.isCompressObjects());
		Assert.assertFalse(p.isKeepLatest());
		Assert.assertEquals(50, p.getLeaveRate());
	}

	@Test
	public void testMissingOrInvalidCapacity() {
		RuntimeWeaverParameters p = new RuntimeWeaverParameters("format=prometbyte");
		Assert.assertEquals(Mode.ByteCapacity, p.getMode());
		Assert.assertEquals(-1L, p.getCapacity());
		p = new RuntimeWeaverParameters("format=prometbyte,capacity=lots");
		Assert.assertEquals(-1L, p.getCapacity());
		Assert.assertEquals("lots", p.getCapacityOption());
	}

	@Test
	public void testPrometIsUnchanged() {
		RuntimeWeaverParameters p = new RuntimeWeaverParameters("format=promet,size=100");
		Assert.assertEquals(Mode.Proposed, p.getMode());
		Assert.assertEquals(100, p.getBufferSize());
	}
}

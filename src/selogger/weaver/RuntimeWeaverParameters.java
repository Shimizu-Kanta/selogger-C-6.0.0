package selogger.weaver;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import selogger.logging.io.FilterLogger.PartialSaveStrategy;
import selogger.logging.io.LatestEventLogger.ObjectRecordingStrategy;
import selogger.logging.io.ProposedMethodLogger.PrometObjectRecordingStrategy;
import selogger.logging.util.ObjectIdFile.ExceptionRecording;
import selogger.weaver.RuntimeWeaver.Mode;

/**
 * Parameters for controlling the behavior of a runtime weaver.
 */
public class RuntimeWeaverParameters {

	private static final String DEFAULT_TRACE_FILENAME = "trace";
	private static final String DEFAULT_WEAVERLOG_FILENAME = "weaverlog.txt";

	private static final String[] SYSTEM_PACKAGES = { "sun/", "com/sun/", "java/", "javax/", "javafx/", "jdk/" };
	private static final String ARG_SEPARATOR = ",";

	private static Pattern timePattern = Pattern.compile(".*(\\{time:([^}]+)\\}).*");

	private String output_dirname = null;

	private String weaveOption = WeaveConfig.KEY_RECORD_ALL;

	private String traceFileName = null;

	private String weaverLogFileName = null;

	private boolean outputJson = true;

	/**
	 * Dump woven class files (mainly for debugging)
	 */
	private boolean dumpClass = false;

	/**
	 * The number of events recorded per code location
	 */
	private int bufferSize = 32;

	/**
	 * Strategy to keep objects on memory
	 */
	private ObjectRecordingStrategy keepObject = ObjectRecordingStrategy.Strong;

	private PrometObjectRecordingStrategy ProposedkeepObject = PrometObjectRecordingStrategy.Strong;


	/**
	 * If true, automatic filtering for security manager classes is disabled
	 */
	private boolean weaveSecurityManagerClass = false;

	/**
	 * If false, String content is discarded.
	 */
	private boolean recordString = true;

	/**
	 * If true, timestamps are recorded for each event.
	 */
	private boolean recordTime = false;

	/**
	 * Strategy to record exceptions
	 */
	private ExceptionRecording recordExceptions = ExceptionRecording.MessageAndStackTrace;

	/**
	 * Package/class names (prefix) excluded from logging
	 */
	private ArrayList<String> excludedNames;

	/**
	 * Exceptional package/class names (prefix) included in logging, ignoring
	 * excludedNames
	 */
	private ArrayList<String> includedNames;

	/**
	 * Location names (substring) excluded from logging
	 */
	private ArrayList<String> excludedLocations;

	private HashMap<String, DataInfoPattern> dataIdPatterns;

	/**
	 * Allow nested intervals for logstart and logend
	 */
	private boolean allowNestedIntervals = false;

	/**
	 * Specify whether a partial trace is stored or not
	 */
	private PartialSaveStrategy partialSave = PartialSaveStrategy.No;

	private Mode mode = Mode.FixedSize;

	/**
	 * A shared instance to generate the same datetime for files
	 */
	private Date currentDate = new Date();

	private boolean show_bufferSize = false;

	/**
	 * 提案手法の低水位で削除を行った際の残す割合
	 */
	private int leave_rate = 80;

	/**
	 * 提案手法で、全体削除時に決まった共通上限 k を削除後も各 buffer の保持上限として
	 * 効かせ続けるかどうか。挙動が変わるため既定は false。
	 */
	private boolean keepK = false;

	/**
	 * 提案手法で、共通上限 k が 0 になった（1 イベント種別あたり 1 件も保持できない）ときに、
	 * トレースの保存自体を諦めるかどうか。挙動が変わるため既定は false。
	 */
	private boolean abortOnZeroK = false;

	/**
	 * 容量制御モード（format=prometbyte）の容量 B（バイト）。未指定・不正な値なら -1。
	 */
	private long capacity = -1;

	/**
	 * capacity= に指定された文字列（エラーメッセージ用）。
	 */
	private String capacityOption = null;

	/**
	 * 容量制御モードで、メソッド情報を methods 一覧にまとめるかどうか。
	 */
	private boolean compressMethods = true;

	/**
	 * 容量制御モードで、オブジェクトの型名・文字列を objects 一覧にまとめるかどうか。
	 */
	private boolean compressObjects = true;

	/**
	 * 容量制御モードで、容量に収まる場合だけ各イベント種類の最新1件を残すかどうか。
	 */
	private boolean keepLatest = true;

	public RuntimeWeaverParameters(String args) {
		if (args == null)
			args = "";
		String[] a = args.split(ARG_SEPARATOR);
		includedNames = new ArrayList<String>();
		excludedNames = new ArrayList<String>();
		excludedLocations = new ArrayList<String>();
		dataIdPatterns = new HashMap<>();
		for (String pkg : SYSTEM_PACKAGES)
			excludedNames.add(pkg);

		for (String arg : a) {
			if (arg.startsWith("output=")) {
				output_dirname = fillTimePattern(arg.substring("output=".length()));
			} else if (arg.startsWith("trace=")) {
				traceFileName = fillTimePattern(arg.substring("trace=".length()));
			} else if (arg.startsWith("weaverlog=")) {
				weaverLogFileName = fillTimePattern(arg.substring("weaverlog=".length()));
			} else if (arg.startsWith("weave=")) {
				weaveOption = arg.substring("weave=".length());
			} else if (arg.startsWith("dump=")) {
				String classDumpOption = arg.substring("dump=".length());
				dumpClass = classDumpOption.equalsIgnoreCase("true");
			} else if (arg.startsWith("size=")) {
				bufferSize = Integer.parseInt(arg.substring("size=".length()));
				if (bufferSize < 4)
					bufferSize = 4;
			} else if (arg.startsWith("weavesecuritymanager=")) {
				weaveSecurityManagerClass = Boolean.parseBoolean(arg.substring("weavesecuritymanager=".length()));
			} else if (arg.startsWith("json=")) {
				String param = arg.substring("json=".length());
				outputJson = param.equalsIgnoreCase("true");
			} else if (arg.startsWith("keepobj=")) {
				String param = arg.substring("keepobj=".length());
				if (param.equalsIgnoreCase("true") || param.equalsIgnoreCase("strong")) {
					keepObject = ObjectRecordingStrategy.Strong;
					ProposedkeepObject = PrometObjectRecordingStrategy.Strong;
				} else if (param.equalsIgnoreCase("false") || param.equalsIgnoreCase("weak")) {
					keepObject = ObjectRecordingStrategy.Weak;
					ProposedkeepObject = PrometObjectRecordingStrategy.Weak;
				} else if (param.equalsIgnoreCase("id")) {
					keepObject = ObjectRecordingStrategy.Id;
					ProposedkeepObject = PrometObjectRecordingStrategy.Id;
				}
			} else if (arg.startsWith("logstart=")) {
				DataInfoPattern p = new DataInfoPattern(arg.substring("logstart=".length()));
				if (p != null)
					dataIdPatterns.put("logstart", p);
			} else if (arg.startsWith("logend=")) {
				DataInfoPattern p = new DataInfoPattern(arg.substring("logend=".length()));
				if (p != null)
					dataIdPatterns.put("logend", p);
			} else if (arg.startsWith("lognested=")) {
				String option = arg.substring("lognested=".length());
				allowNestedIntervals = option.equalsIgnoreCase("true");
			} else if (arg.startsWith("logsave=")) {
				String option = arg.substring("logsave=".length());
				partialSave = PartialSaveStrategy.No;
				if (option.equalsIgnoreCase("partial")) {
					partialSave = PartialSaveStrategy.WriteAndReset;
				} else if (option.equalsIgnoreCase("snapshot")) {
					partialSave = PartialSaveStrategy.WriteSnapshot;
				}
			} else if (arg.startsWith("watch=")) {
				DataInfoPattern p = new DataInfoPattern(arg.substring("watch=".length()));
				if (p != null)
					dataIdPatterns.put("watch", p);
			} else if (arg.startsWith("string=")) {
				String param = arg.substring("string=".length());
				recordString = Boolean.parseBoolean(param);
			} else if (arg.startsWith("timestamp=")) {
				String param = arg.substring("timestamp=".length());
				recordTime = Boolean.parseBoolean(param);
			} else if (arg.startsWith("exception=")) {
				String param = arg.substring("exception=".length());
				if (param.equalsIgnoreCase("message")) {
					recordExceptions = ExceptionRecording.Message;
				} else if (param.equalsIgnoreCase("false") || param.equalsIgnoreCase("none")) {
					recordExceptions = ExceptionRecording.Disabled;
				} else {
					recordExceptions = ExceptionRecording.MessageAndStackTrace;
				}
			} else if (arg.startsWith("e=")) {
				String prefix = arg.substring("e=".length());
				if (prefix.length() > 0) {
					prefix = prefix.replace('.', '/');
					excludedNames.add(prefix);
				}
			} else if (arg.startsWith("i=")) {
				String prefix = arg.substring("i=".length());
				if (prefix.length() > 0) {
					prefix = prefix.replace('.', '/');
					includedNames.add(prefix);
				}
			} else if (arg.startsWith("exlocation=")) {
				String location = arg.substring("exlocation=".length());
				if (location.length() > 0) {
					excludedLocations.add(location);
				}
			} else if (arg.startsWith("format=")) {
				String opt = arg.substring("format=".length()).toLowerCase();
				if (opt.equals("freq")) {
					mode = Mode.Frequency;
				} else if (opt.equals("before")) {
					mode = Mode.ExecuteBefore;
				} else if (opt.equals("discard")) {
					mode = Mode.Discard;
				} else if (opt.equals("omni") || opt.equals("omnitext")) {
					mode = Mode.TextStream;
				} else if (opt.equals("stream") || opt.equals("omnibinary")) {
					mode = Mode.BinaryStream;
				} else if (opt.equals("latest") || opt.equals("nearomni") || opt.equals("near-omni")) {
					mode = Mode.FixedSize;
				} else if (opt.equals("proposed") || opt.equals("promet")) {
					mode = Mode.Proposed;
				} else if (opt.equals("prometbyte") || opt.equals("promet-byte")) {
					mode = Mode.ByteCapacity;
				} else {
					mode = Mode.Invalid;
				}
			} else if (arg.startsWith("showbuffersize=")) {
				String param = arg.substring("showbuffersize=".length());
				show_bufferSize = Boolean.parseBoolean(param);
			} else if (arg.startsWith("leaverate=")) {
				String param = arg.substring("leaverate=".length());
				try {
					leave_rate = Integer.parseInt(param);
					if (leave_rate < 1 || leave_rate > 99) {
						leave_rate = 80;
					}
				} catch (NumberFormatException e) {
					leave_rate = 80;
				}
			} else if (arg.startsWith("keepk=")) {
				String param = arg.substring("keepk=".length());
				keepK = Boolean.parseBoolean(param);
			} else if (arg.startsWith("abortonzerok=")) {
				String param = arg.substring("abortonzerok=".length());
				abortOnZeroK = Boolean.parseBoolean(param);
			} else if (arg.startsWith("capacity=")) {
				capacityOption = arg.substring("capacity=".length());
				capacity = parseCapacity(capacityOption);
			} else if (arg.startsWith("compressmethods=")) {
				compressMethods = Boolean.parseBoolean(arg.substring("compressmethods=".length()));
			} else if (arg.startsWith("compressobjects=")) {
				compressObjects = Boolean.parseBoolean(arg.substring("compressobjects=".length()));
			} else if (arg.startsWith("keeplatest=")) {
				keepLatest = Boolean.parseBoolean(arg.substring("keeplatest=".length()));
			}
		}
	}

	/**
	 * 容量の指定を解釈する。K / M / G は 10 進（1K = 1,000、1M = 1,000,000、1G = 1,000,000,000）。
	 * 末尾の B は省略できる（500MB、500M、500000000 はどれも同じ）。小数（1.5G）も受け付け、端数は切り捨てる。
	 *
	 * @param s 指定された文字列
	 * @return 容量（バイト）。解釈できない、または 1 未満なら -1
	 */
	public static long parseCapacity(String s) {
		if (s == null) return -1;
		String t = s.trim().toUpperCase();
		if (t.endsWith("B")) t = t.substring(0, t.length() - 1).trim();
		if (t.isEmpty()) return -1;
		long multiplier = 1;
		char unit = t.charAt(t.length() - 1);
		if (unit == 'K') multiplier = 1000L;
		else if (unit == 'M') multiplier = 1000L * 1000L;
		else if (unit == 'G') multiplier = 1000L * 1000L * 1000L;
		if (multiplier != 1) t = t.substring(0, t.length() - 1).trim();
		try {
			java.math.BigDecimal value = new java.math.BigDecimal(t).multiply(java.math.BigDecimal.valueOf(multiplier));
			long bytes = value.setScale(0, java.math.RoundingMode.FLOOR).longValueExact();
			return (bytes >= 1) ? bytes : -1;
		} catch (NumberFormatException | ArithmeticException e) {
			return -1;
		}
	}

	/**
	 * @return a directory name. This method returns null if no directory is
	 *         specified
	 */
	public String getOutputDirname() {
		return output_dirname;
	}

	public File getTraceFile() {
		if (traceFileName == null) {
			String filename = DEFAULT_TRACE_FILENAME + (outputJson ? ".json" : ".txt");
			if (getOutputDirname() != null) {
				return new File(getOutputDir(), filename);
			} else {
				return new File(filename);
			}
		} else {
			return new File(traceFileName);
		}
	}
	
	public File getOutputDir() {
		File outputDir = null;
		if (output_dirname != null) {
			outputDir = new File(output_dirname); 
			if (!outputDir.exists()) {
				outputDir.mkdirs();
			}
		}
		return outputDir;
	}

	public File getWeaverLogFile() {
		if (weaverLogFileName == null) {
			if (getOutputDirname() != null) {
				return new File(getOutputDir(), DEFAULT_WEAVERLOG_FILENAME);
			} else {
				// Weaver log is not created by default
				return null;
			}
		} else {
			return new File(weaverLogFileName);
		}
	}

	public String getWeaveOption() {
		return weaveOption;
	}

	public boolean isDumpClassEnabled() {
		return dumpClass;
	}

	public Mode getMode() {
		return mode;
	}

	public int getBufferSize() {
		return bufferSize;
	}

	public ObjectRecordingStrategy getObjectRecordingStrategy() {
		return keepObject;
	}

	public PrometObjectRecordingStrategy getPrometObjectRecordingStrategy() {
		return ProposedkeepObject;
	}

	public boolean isOutputJsonEnabled() {
		return outputJson;
	}

	public ExceptionRecording isRecordingExceptions() {
		return recordExceptions;
	}

	public boolean isRecordingString() {
		return recordString;
	}

	public boolean isRecordingTime() {
		return recordTime;
	}

	public boolean isWeaveSecurityManagerClassEnabled() {
		return weaveSecurityManagerClass;
	}

	public Map<String, DataInfoPattern> getLoggingTargetOptions() {
		return dataIdPatterns;
	}

	public boolean isNestedIntervalsAllowed() {
		return allowNestedIntervals;
	}

	public PartialSaveStrategy getPartialSaveStrategy() {
		return partialSave;
	}

	public boolean getShowBufferSize(){
		return show_bufferSize;
	}

	public int getLeaveRate() {
		return leave_rate;
	}

	public boolean getKeepK() {
		return keepK;
	}

	public boolean getAbortOnZeroK() {
		return abortOnZeroK;
	}

	/**
	 * @return 容量制御モードの容量 B（バイト）。未指定・不正な値なら -1
	 */
	public long getCapacity() {
		return capacity;
	}

	/**
	 * @return capacity= に指定された文字列。未指定なら null
	 */
	public String getCapacityOption() {
		return capacityOption;
	}

	public boolean isCompressMethods() {
		return compressMethods;
	}

	public boolean isCompressObjects() {
		return compressObjects;
	}

	public boolean isKeepLatest() {
		return keepLatest;
	}

	/**
	 * This method checks whether a given class is a logging target or not.
	 * 
	 * @param className specifies a class. A package separator is "/".
	 * @return true if it is excluded from logging.
	 */
	public boolean isExcludedFromLogging(String className) {
		if (className.startsWith("selogger/") && !className.startsWith("selogger/testdata/"))
			return true;
		boolean excluded = false;
		for (String ex : excludedNames) {
			if (className.startsWith(ex)) {
				excluded = true;
				break;
			}
		}
		for (String prefix : includedNames) {
			if (className.startsWith(prefix)) {
				excluded = false;
				break;
			}
		}
		return excluded;
	}

	/**
	 * This method checks whether a given class is a logging target or not.
	 * 
	 * @param location is a loaded location (e.g. JAR or file path).
	 * @return true if it is excluded from logging.
	 */
	public boolean isExcludedLocation(String location) {
		for (String ex : excludedLocations) {
			if (location.contains(ex)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Fill time in the {time} and {time:format} patterns
	 * 
	 * @param s
	 * @return
	 */
	public String fillTimePattern(String s) {
		if (s.contains("{time}")) {
			SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd-HHmmssSSS");
			s = s.replace("{time}", f.format(currentDate));
		} else {
			Matcher m = timePattern.matcher(s);
			if (m.matches()) {
				SimpleDateFormat f = new SimpleDateFormat(m.group(2));
				s = s.replace(m.group(1), f.format(currentDate));
			}
		}
		return s;
	}

}

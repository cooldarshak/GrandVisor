"""Repeatable source inventory, not an automatic code-removal or performance claim."""
import argparse
import json
from pathlib import Path
import re
import subprocess

MIN_API = 31
CODES = {"M": 23, "N": 24, "N_MR1": 25, "O": 26, "O_MR1": 27,
         "P": 28, "Q": 29, "R": 30, "S": 31, "S_V2": 32,
         "TIRAMISU": 33, "UPSIDE_DOWN_CAKE": 34, "VANILLA_ICE_CREAM": 35, "BAKLAVA": 36}
API_CHECK = re.compile(r'\bSDK_INT\s*(>=|<=|==|!=|>|<)\s*(?:(?:Build\.)?VERSION_CODES\.)?(\d+|[A-Z][A-Z_0-9]*)')
API_CHECK_REVERSED = re.compile(r'\b(?:(?:Build\.)?VERSION_CODES\.)?(\d+|[A-Z][A-Z_0-9]*)\s*'
                                r'(>=|<=|==|!=|>|<)\s*(?:(?:android\.os\.)?(?:Build\.)?VERSION\.)?SDK_INT\b')
REVERSED_OPERATORS = {">=": "<=", "<=": ">=", ">": "<", "<": ">", "==": "==", "!=": "!="}
API_ANNOTATION = re.compile(r'@(?:\w+\.)?(RequiresApi|TargetApi)\b')
CATEGORIES = {
    "surface": re.compile(r'\b(SurfaceControl|SurfaceView|TextureView|SurfaceTexture|setVideoSurface\w*|eglSwapBuffers|eglCreate\w*Surface|MediaCodec)\b'),
    "jni_reflection_r8": re.compile(r'\b(System\.loadLibrary|RegisterNatives|JNI_OnLoad|Class\.forName|GetMethodID|GetFieldID|external\s+fun|native\s+\w+|proguardFiles|isMinifyEnabled|consumerProguardFiles)\b|^-keep'),
    "performance": re.compile(r'\b(PerformanceHintManager|FrameMetrics|FrameTimeline|setFrameRate|Choreographer|RenderNode|Trace\.beginSection|allocateDirect)\b'),
    "reflective_dispatch": re.compile(r'\b(Class\.forName|getDeclaredMethod|getDeclaredConstructor|getMethod|getField|ServiceLoader|MethodHandles|dlsym|dlopen|FindClass|GetStaticMethodID)\b|OPTIONS_PROVIDER_CLASS_NAME'),
    "surface_public_api": re.compile(r'\b(SurfaceControlViewHost|SurfacePackage|setChildSurfacePackage|createWindowContext|registerFrameCommitCallback|setZOrderOnTop|setFrameRate|PerformanceHintManager)\b'),
    "native_abi": re.compile(r'\b(abiFilters|ANDROID_ABI|CARGO_NDK|JNI_OnLoad|RegisterNatives|System\.loadLibrary|target_arch)\b'),
    "manifest_component": re.compile(r'<(?:activity|service|receiver|provider|meta-data|uses-permission|uses-feature)\b'),
    "dependency": re.compile(r'\b(implementation|api|compileOnly|runtimeOnly|testImplementation|androidTestImplementation|compileSdk|minSdk|targetSdk|coreLibraryDesugaring|isCoreLibraryDesugaringEnabled|jvmTarget|sourceCompatibility|targetCompatibility)\s*[(=]'),
}

def classify(op, api):
    if api is None:
        return "manual-review"
    if op == ">=" and api <= MIN_API or op == ">" and api < MIN_API or op == "!=" and api < MIN_API:
        return "always-true-on-supported-os"
    if op == "<" and api <= MIN_API or op == "<=" and api < MIN_API or op == "==" and api < MIN_API:
        return "always-false-on-supported-os"
    return "supported-version-dependent"

def scan_text(path, source):
    hits = []
    for index, line in enumerate(source.splitlines(), 1):
        stripped = line.strip()
        if not stripped or stripped.startswith(("//", "#", "*", "/*")):
            continue
        # The qualification helper takes the platform API level as an argument.
        guard_line = re.sub(r'\bsdk\b', 'SDK_INT', line) if path.endswith('/A3DeviceQualification.kt') else line
        for match in API_CHECK.finditer(guard_line):
            op, value = match.groups()
            api = int(value) if value.isdigit() else CODES.get(value)
            hits.append({"path": path, "line": index, "category": "api_guard", "api": api,
                         "operator": op, "classification": classify(op, api), "source": stripped[:300]})
        for match in API_CHECK_REVERSED.finditer(guard_line):
            value, reversed_op = match.groups()
            api = int(value) if value.isdigit() else CODES.get(value)
            op = REVERSED_OPERATORS[reversed_op]
            hits.append({"path": path, "line": index, "category": "api_guard", "api": api,
                         "operator": op, "classification": classify(op, api), "source": stripped[:300]})
        if API_ANNOTATION.search(line):
            hits.append({"path": path, "line": index, "category": "api_annotation",
                         "classification": "manual-review", "source": stripped[:300]})
        for category, pattern in CATEGORIES.items():
            if pattern.search(stripped):
                hits.append({"path": path, "line": index, "category": category,
                             "classification": "inventory-only", "source": stripped[:300]})
    return hits

# Reviewed conditions on supported API31+; exact anchors retain vendor fallbacks.
MAIN_PREFIX = "app/src/main/java/app/grandvisor/"
REVIEWED_GUARDS = {
    "CatchUpCodecAdapter.kt": [
        ("if(!overlap && Build.VERSION.SDK_INT>=34) MediaCodec.BUFFER_FLAG_DECODE_ONLY else 0",
         "API34+ suppresses reference-only output in the codec. API31–33 release tagged outputs without rendering."),
    ],
    "Calendar.kt": [("SDK_INT >= 33", "notification permission API33")],
    "Reminders.kt": [("SDK_INT >= 33", "notification permission API33")],
    "PitwallInstallStatusReceiver.kt": [("SDK_INT >= 33", "typed parcelable API33; legacy overload API31/32")],
    "Transcriber.kt": [
        ("private val onDevice = Build.VERSION.SDK_INT >= 33", "audio-source speech requires API33"),
        ("private val service: ComponentName? = if (Build.VERSION.SDK_INT < 33)", "disable incompatible file speech below API33"),
        ("private val hasService = Build.VERSION.SDK_INT >= 33", "speech availability for file input API33+"),
        ("if (Build.VERSION.SDK_INT < 33 || checkedOnDevice || !useOnDevice)", "API33 recognition-support callback and model download guard"),
        ('if (Build.VERSION.SDK_INT < 33) throw IOException("File speech recognition requires Android 13")', "reject file transcription before any API33-only execution"),
    ],
    "HudPanelSurface.kt": [
        ("if(Build.VERSION.SDK_INT>=34){ // publish committed child", "API34 public SurfacePackage child visibility; API31-33 attached before frame readiness"),
        ("if(Build.VERSION.SDK_INT>=34){ // acquire public child control", "API34 getSurfaceControl; API31-33 public immediate SurfacePackage transfer"),
    ],
    "OverlayRawMarkerView.kt": [
        ("if(Build.VERSION.SDK_INT>=34){ // publish committed child", "API34 public child visibility after EGL swap; API31-33 attached before frame readiness"),
        ("if(Build.VERSION.SDK_INT>=34){ // acquire public child control", "API34 getSurfaceControl; API31-33 public immediate SurfacePackage transfer"),
        ("if(Build.VERSION.SDK_INT>=33){", "API33 public touchable region; API31-32 same-process pointer forwarding"),
    ],
    "A3DeviceQualification.kt": [
        ("sdk == 31", "API31 TCL G09-specific codec workaround shared with device diagnostics"),
        ('put("sharedRawSurfaceApiEligible",Build.VERSION.SDK_INT>=34)', "Diagnostic-only advertised eligibility mirrors existing API34 combined raw admission; no new API call or lower-version route change")],
    "PlanJCombinedHud.kt": [("if(Build.VERSION.SDK_INT<34||roles.isEmpty()", "Atomic bounded combined SurfacePackage visibility API34; original inline fallback on API31-33")],
    "PlanJMapHost.kt": [("if(Build.VERSION.SDK_INT<34)return", "Independent map requires public atomic child visibility; preserve full inline map below API34")],
    "PlanJRenderScope.kt": [("if(android.os.Build.VERSION.SDK_INT<34 &&", "Older SurfacePackage attach cannot hide first frame; opaque docked tower only")],
    "WindowFrameDiagnostics.kt": [("SDK_INT >= 36", "FRAME_TIMELINE_VSYNC_ID API36")],
    "cast/local/PitwallDiscovery.kt": [("SDK_INT >= 34", "hostAddresses API34; legacy IPv4 path retained")],
}

def review_guards(records):
    reviewed, unknown = [], []
    for hit in records:
        if hit["category"] != "api_guard" or not hit["path"].startswith(MAIN_PREFIX):
            continue
        path = hit["path"][len(MAIN_PREFIX):]
        matches = [(anchor, reason) for anchor, reason in REVIEWED_GUARDS.get(path, ())
                   if anchor in hit["source"]]
        if len(matches) == 1 and hit["classification"] == "supported-version-dependent":
            hit["review"] = matches[0][1]
            reviewed.append((path, matches[0][0]))
        else:
            unknown.append(hit)
    expected = {(p,a) for p, rules in REVIEWED_GUARDS.items() for a,_ in rules}
    missing = sorted(expected-set(reviewed))
    duplicate = len(reviewed) != len(set(reviewed))
    return {"expected":len(expected),"reviewed":len(reviewed),"unreviewed":unknown,
            "missing_anchors":missing,"duplicate":duplicate,
            "complete":not unknown and not missing and not duplicate}

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--require-reviewed-production-guards", action="store_true")
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    tracked = subprocess.check_output(["git", "ls-files", "-z"], cwd=root).decode().split("\0")
    records, count = [], 0
    for name in sorted(tracked):
        file = root / name
        if file.suffix not in {".kt", ".java", ".rs", ".cpp", ".h", ".kts", ".pro", ".toml", ".xml", ".sh", ".py", ".yml"}:
            continue
        if not name.startswith(("app/", "native/", "macrobenchmark/", "gradle/", "scripts/", ".github/workflows/")):
            continue
        if name == "scripts/android12_audit.py" or name.startswith("scripts/test_"):
            continue
        records.extend(scan_text(name, file.read_text(encoding="utf-8", errors="replace")))
        count += 1
    summary = {}
    for record in records:
        category = record["category"] + ":" + record["classification"]
        summary[category] = summary.get(category, 0) + 1
    review = review_guards(records)
    output = {"min_api": MIN_API, "files_scanned": count, "summary": summary,
              "reviewed_production_guards": review,
              "limitations": "Line-level inventory; condition nesting, dependencies and vendor capability need human review. Not a performance or DRM proof.",
              "findings": records}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"files_scanned": count, "summary": summary, "reviewed_production_guards": review}, sort_keys=True))
    if args.require_reviewed_production_guards and not review["complete"]:
        raise SystemExit("Production API guards require explicit classification")

if __name__ == "__main__":
    main()

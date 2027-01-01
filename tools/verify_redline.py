#!/usr/bin/env python3
"""Lumetro 缓存红线 + 关键安全落点门禁（v8.42 起纳入 CI 必过步骤）。

缓存红线定义：codexd.py 内 5 块 system 前缀符号 AST 逐字节不变，
ui/index.html 与 ui/chat.html MD5 不变；任何改动都不应触碰这些字节。
本脚本零外部依赖，可在 CI 与本地直接运行：python3 tools/verify_redline.py
"""
import ast
import hashlib
import pathlib
import py_compile
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
CODEXWEB = ROOT / "app/src/main/assets/payload/codexweb"
PY = CODEXWEB / "codexd.py"
GRADLE = ROOT / "app/build.gradle.kts"

FIVE = {
    "CTX_CONTRACT": "b015910e",
    "DEVICE_ACTIONS": "b0b4608f",
    "device_validate": "c1b117e9",
    "AGENT_ACTIONS": "00e19164",
    "AGENT_DECIDE_PROMPT": "add62c4f",
}
HTML = {
    "ui/index.html": "5c02b9015db5e622f9a0fa29aae9084c",
    "ui/chat.html": "bf8834ded8bb24136c8e819fae650468",
}


def check_redline():
    s = PY.read_text(encoding="utf-8")
    tree = ast.parse(s)
    lines = s.splitlines(True)
    seen = set()
    for node in tree.body:
        if isinstance(node, (ast.Assign, ast.AnnAssign)):
            targets = node.targets if isinstance(node, ast.Assign) else [node.target]
            names = [t.id for t in targets if isinstance(t, ast.Name)]
        elif isinstance(node, ast.FunctionDef):
            names = [node.name]
        else:
            continue
        for name in names:
            if name in FIVE:
                h = hashlib.md5("".join(lines[node.lineno - 1:node.end_lineno]).encode()).hexdigest()[:8]
                assert h == FIVE[name], "红线符号漂移 %s: %s != %s" % (name, h, FIVE[name])
                seen.add(name)
    assert seen == set(FIVE), "缺失红线符号: %s" % (set(FIVE) - seen)
    for rel, md5 in HTML.items():
        got = hashlib.md5((CODEXWEB / rel).read_bytes()).hexdigest()
        assert got == md5, "HTML 红线漂移 %s: %s != %s" % (rel, got, md5)
    py_compile.compile(str(PY), doraise=True)
    print("[PASS] 缓存红线：5 符号 + 2 HTML + py_compile")


def check_security():
    ocr = (ROOT / "app/src/main/java/ru/queuejw/lumetro/ai/OcrBridgeReceiver.kt").read_text(encoding="utf-8")
    assert "cx-ocr-bridge-2026" not in ocr, "P0-1 公开固定 Token 未移除"
    assert "getOrCreateToken" in ocr and "isSameSignature" in ocr
    assert (ROOT / "app/src/main/java/ru/queuejw/lumetro/ai/OcrBridgePairActivity.kt").exists()

    wc = (ROOT / "app/src/main/java/ru/queuejw/lumetro/web/WebConsoleActivity.java").read_text(encoding="utf-8")
    assert "safePayloadDir" in wc and "ALLOW_RECEIVE_KINDS" in wc, "P0-2 路径白名单缺失"
    assert "syncJsInterfaces" in wc and "removeJavascriptInterface" in wc, "P0-3 JS 接口隔离缺失"
    assert "wv.destroy()" in wc, "P1-1 WebView 销毁缺失"

    wf = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/weather/WeatherFetcher.kt").read_text(encoding="utf-8")
    assert "71a91885" not in wf and "e35f9642" not in wf, "P0-4 天气 API Key 仍硬编码"

    bs = (ROOT / "app/src/main/java/ru/queuejw/lumetro/web/BackendService.java").read_text(encoding="utf-8")
    el = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/freeform/util/ExternalLogger.kt").read_text(encoding="utf-8")
    cd = PY.read_text(encoding="utf-8")
    for label, text in (("BackendService", bs), ("ExternalLogger", el), ("codexd.py", cd)):
        assert "cxkey=" in text and "cx_lan=" in text, "P0-5 脱敏缺失: " + label

    manifest = (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    assert manifest.count('android:name="android.permission.SYSTEM_ALERT_WINDOW"') == 1
    assert "SYSTEM_OVERLAY_WINDOW" not in manifest
    print("[PASS] 安全落点：P0-1~P0-5 + P1-1 + Manifest 去重")


def check_stability():
    cd = PY.read_text(encoding="utf-8")
    tree = ast.parse(cd)
    lines = cd.splitlines(True)
    abort_tree = None
    for node in tree.body:
        if isinstance(node, ast.FunctionDef) and node.name == "_dc_abort_active":
            abort_tree = node
    assert abort_tree is not None
    bad = [n for n in ast.walk(abort_tree)
           if isinstance(n, ast.Call) and isinstance(n.func, ast.Attribute)
           and n.func.attr == "close"
           and isinstance(n.func.value, ast.Name) and n.func.value.id == "conn"]
    assert not bad, "v8.43 P0-1 取消线程仍并发 conn.close()"
    assert "ValueError, AttributeError) as nex" in cd, "v8.43 P0-1 AttributeError 兜底缺失"
    assert "未进入真实导航态" in cd, "v8.43 P0-2 导航态硬校验缺失"
    assert "def _nav_active_state" in cd, "v8.44 P0-1 高德导航 HUD 统一判定缺失"
    assert '"nav_active"' in cd and "plan_stream_retry" in cd, "v8.44 修复落点缺失"
    assert "def _nav_min_distance_pick" in cd and "def _nav_cta_pick" in cd, "v8.45 最小距离/按钮优先落点缺失"
    assert '"tap_nav_cta"' in cd, "v8.45 流程按钮优先算子缺失"
    assert "def _nav_keyboard_active" in cd and "def _nav_on_route_edit_page" in cd \
        and "def _nav_dest_mismatch" in cd, "v8.46 键盘/编辑页/终点一致性落点缺失"
    assert 'policy-stop", "nav_dest_mismatch"' in cd, "v8.46 终点偏离止损落点缺失"
    assert '(goal_reject_count[0] >= 1 and _verdict != "achieved")' in cd, \
        "v8.46 历史驳回污染修复缺失"
    assert "def _nav_home_page" in cd and '"查路线"' in cd, "v8.47 首页查路线排除缺失"
    assert "继续导航" in cd and "def _stage_goal_pkg" in cd, "v8.47 导航态/阶段归属修复缺失"
    assert "def _nav_plain_label" in cd and "def _nav_exact_rank" in cd \
        and "_NAV_ADDR_REGION_RE" in cd, "v8.48 同名候选消歧落点缺失"
    assert '"tap_nav_dest"' in cd and '"tap_nav_dest", "tap_nav_cta"' in cd, \
        "v8.48 模板结果条目消歧步骤缺失"
    assert "local-relocate-skip" in cd and "_batch_queue.clear()" in cd, \
        "v8.48 本地算子竞争/陈旧决策清理缺失"
    assert "def _nav_on_route_edit_page" in cd and "addr_lines" in cd, \
        "v8.48 结果页误判纯编辑页修复缺失"
    assert '"/api/chat/pause"' in cd and "def pause(self, job_id=None)" in cd \
        and 'job["pause"].is_set()' in cd and 'mode="pause"' in cd, \
        "v8.49 后端暂停到询问态落点缺失"
    acc = (ROOT / "app/src/main/java/ru/queuejw/lumetro/ai/AiConsoleClient.kt").read_text(encoding="utf-8")
    alo = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/AiLogOverlay.kt").read_text(encoding="utf-8")
    psb = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/PendingStickyBar.kt").read_text(encoding="utf-8")
    assert "fun pauseToAsk()" in acc and "fun isPaused()" in acc \
        and 'pendingMode == "pause"' in acc and 'detail.contains("任务已暂停")' in acc, \
        "v8.49 原生暂停态与模式识别缺失"
    assert "clicked -> pause to ask (not stop)" in alo \
        and "clicked -> force stop from paused ask" in alo, \
        "v8.49 活动指示器暂停/二次强制停止缺失"
    assert 'barMode == "pause"' in psb, "v8.49 询问窗口 pause 模式缺失"
    wca = (ROOT / "app/src/main/java/ru/queuejw/lumetro/web/WebConsoleActivity.java").read_text(encoding="utf-8")
    wbm = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/freeform/WorkbenchManager.kt").read_text(encoding="utf-8")
    el = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/freeform/util/ExternalLogger.kt").read_text(encoding="utf-8")
    assert "WorkbenchManager.hideWorkbench()" in wca \
        and "WorkbenchManager.showWorkbench()" in wca \
        and "public static void ensureFloatShown()" in wca \
        and "isLandscapeWorkbench()" in wbm, "v8.49 横屏工作台/AI 窗同步显隐缺失"
    assert "ExternalLogger.clearAll(WebConsoleActivity.this)" in wca and "fun clearAll(context: Context)" in el, \
        "v8.49 调试日志全量清理缺失"
    assert '_BROWSER_WORDS_RE' in cd and '_NEGATE_BILI_RE' in cd \
        and '"com.quark.browser"' in cd and "def _form_app_guard" in cd \
        and "form = _form_app_guard(form, _goal_for_slot" in cd, \
        "v8.50 浏览器应用识别与编排表纠偏缺失"
    assert '_m = mode if mode in ("followup", "pause") else "slot"' in cd \
        and '_pending_set(_qq, _prefix, _goal_for_slot, job.get("sid"), mode=mode)' in cd \
        and 'if _mode == "pause":' in cd, \
        "v8.50 暂停态独立新指令路径缺失"
    assert "def _slot_experience_pkg(goal=\"\")" in cd \
        and "pkg = _slot_experience_pkg(s)" in cd \
        and '"Connection reset by peer"' in cd, \
        "v8.50 经验库封堵与连接重置重试缺失"
    assert 'DEFAULT_BROWSER_TOKEN = "default.browser"' in cd \
        and "def _need_default_browser_search" in cd \
        and 'if _need_default_browser_search(s, stage_pkg):' in cd, \
        "v8.51 默认浏览器路由缺失"
    pc_path = ROOT / "app/src/main/java/ru/queuejw/lumetro/ai/PhoneControl.kt"
    assert 'if (a == "default.browser")' in pc_path.read_text(encoding="utf-8") \
        and 'am start -a android.intent.action.VIEW -d' in pc_path.read_text(encoding="utf-8"), \
        "v8.51 系统默认浏览器 intent 落点缺失"
    assert "def _nav_uri_openapp_arg" in cd \
        and 'emit_vstep("nav-uri-direct"' in cd \
        and "androidamap://keywordNavi?sourceApplication=Lumetro&keyword=$enc&style=2" in pc_path.read_text(encoding="utf-8"), \
        "v8.52 高德 keywordNavi 文字直达缺失"
    wca_path = ROOT / "app/src/main/java/ru/queuejw/lumetro/web/WebConsoleActivity.java"
    pc_src = pc_path.read_text(encoding="utf-8")
    assert "def _amap_inputtips" in cd and "def _nav_poi_openapp_arg" in cd \
        and '"/api/amap/key"' in cd \
        and "private fun navPoiCmd" in pc_src \
        and "androidamap://navi?sourceApplication=Lumetro" in pc_src \
        and "&poiid=" not in pc_src[pc_src.find("private fun navPoiCmd"):pc_src.find("v8.52: 高德 keywordNavi")] \
        and "android.intent.category.DEFAULT" in pc_src[pc_src.find("private fun navPoiCmd"):pc_src.find("v8.52: 高德 keywordNavi")] \
        and "amap_navi_direct pre" in cd and "amap_navi_direct verdict" in cd \
        and "private void showAmapKeyDialog" in wca_path.read_text(encoding="utf-8"), \
        "v8.53/v8.54 高德输入提示+navi 直达、poiid 修复与全链路日志缺失"
    ac_path = ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/sidebar/AccessibilityRecovery.kt"
    assert pc_path.exists() and "private fun ocrFrameTorn" in pc_path.read_text(), "v8.47 OCR 帧同源校验缺失"
    assert ac_path.exists() and "fun openSettingsIfNeeded" in ac_path.read_text(), "v8.47 无障碍设置页节流缺失"
    _rd = cd.find("def _run_device")
    _direct_call = cd.find("_amap_navi_direct_once(\n                            self", _rd)
    _tpl_call = cd.find("_match_flow_template(_flow_goal, screen)", _rd)
    assert "def _amap_navi_direct_once" in cd and "def _direct_wait_result" in cd \
        and 0 < _direct_call < _tpl_call, \
        "v8.55 高德直达必须前置到 nav_to 模板命中之前"
    assert '_pause_set = bool(getattr(job.get("pause"), "is_set"' in cd \
        and "amap_navi_direct skip reason=" in cd \
        and "amap_inputtips nokey=" in cd \
        and 'if _nav_ctx and not job["stop"].is_set() and job.get("pause") is None' not in cd, \
        "v8.56 pause Event 门控修复与全链路跳过日志缺失"
    pc = (ROOT / "app/src/main/java/ru/queuejw/lumetro/ai/PhoneControl.kt").read_text(encoding="utf-8")
    assert '_fast_done = ""' in cd \
        and "_fast_attempted = False" in cd \
        and "_fast_screen(job, budget=1.8)" not in cd \
        and "amap_navi_direct fastpath=0 fallback=orchestrated" in cd \
        and "([] if _fast_done else enumerate(resolved, 1))" in cd \
        and 'if _fast_done:\n            summary = _fast_done' in cd \
        and 'if _nav_ctx and not _fast_attempted:' in cd \
        and 'wantRegion == "navfast"' in pc \
        and '"mode=navfast cost=' in pc \
        and 'time.sleep(3.0)' not in cd.split("def _amap_navi_direct_once")[1].split("def _nav_min_distance_pick")[0], \
        "v8.58 高德直达零前置读屏快路径与 navfast 核验提速落点缺失"
    vp = ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/VoicePermissionActivity.kt"
    pb = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/PendingStickyBar.kt").read_text(encoding="utf-8")
    al = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/AiLogOverlay.kt").read_text(encoding="utf-8")
    mf = (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    assert vp.exists() and "RECORD_AUDIO" in mf and "VoicePermissionActivity" in mf \
        and "SpeechRecognizer" in pb and "TextToSpeech" in pb and "TtsAudioFocus" in pb \
        and "ValueAnimator" in pb and "cornerRadius = dp(ctx, 16).toFloat()" in pb \
        and "ValueAnimator" in al and "heightPxForRadius()" in al, \
        "v8.59 底部指示器动画与询问窗语音对话落点缺失"
    assert "gravity = Gravity.BOTTOM or Gravity.START\n            x = dp(8)\n            y = 0" in al \
        and "y = -dp(4)" not in al \
        and "WindowManager.LayoutParams.WRAP_CONTENT" in pb \
        and "maxLines = 1\n            ellipsize = android.text.TextUtils.TruncateAt.END" in pb \
        and 'def _search_kb_submit_xy' in cd and '_kb_escape_sig' in cd \
        and "search_kb_escape step=" in cd, \
        "v8.60 指示器贴底对齐/询问窗自适应高度/键盘提交补救落点缺失"
    vl = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/VoiceLiveSession.kt").read_text(encoding="utf-8") \
        if (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/VoiceLiveSession.kt").exists() else ""
    vs = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/VoiceLiveService.kt").read_text(encoding="utf-8") \
        if (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/VoiceLiveService.kt").exists() else ""
    mf = (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    assert "_enter_fb" in cd and '("key", "ENTER")' in cd \
        and "search_kb_escape miss" in cd \
        and "AcousticEchoCanceler" in vl and "VAD_RMS" in vl and "onBargeIn" in vl \
        and "FOREGROUND_SERVICE_TYPE_MICROPHONE" in vs and "pauseToAsk" in vs \
        and "fun showLiveVoice" in pb and "fun submitLiveVoice" in pb \
        and "android.permission.FOREGROUND_SERVICE_MICROPHONE" in mf, \
        "v8.61 搜索键盘 ENTER 兜底与原项目实时语音对话/插话打断移植落点缺失"
    tn = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/TaskProgressNotice.kt").read_text(encoding="utf-8")
    nw = (ROOT / "app/src/main/java/ru/queuejw/lumetro/ai/NativeAiChatWindow.kt").read_text(encoding="utf-8")
    assert "fun startListeningLoop" in vl and "startBargeDetector" in vl \
        and "addLocalReplyListener" in vs and "reply speak len=" in vs \
        and "fun toggleVoiceLive" in pb and "fun toggle(ctx: Context)" in vs \
        and "ACTION_VOICE" in tn and "🎤 语音" in nw, \
        "v8.62 语音闭环/双阶段单麦/常驻入口落点缺失"
    st = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/VoiceSelfTest.kt").read_text(encoding="utf-8")
    vp = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/VoicePermissionActivity.kt").read_text(encoding="utf-8")
    assert "queryIntentServices" in st and "EXTRA_PREFER_OFFLINE" in st \
        and "CONCLUSION" in st and "auto_start_selftest" in vp \
        and "offline -> online fallback" in vl and "ACTION_SELFTEST" in tn \
        and "🔍 自检" in nw, \
        "v8.63 一键语音自检/离线回退在线落点缺失"
    acc = (ROOT / "app/src/main/java/ru/queuejw/lumetro/ai/AiConsoleClient.kt").read_text(encoding="utf-8")
    wc = (ROOT / "app/src/main/java/ru/queuejw/lumetro/web/WebConsoleActivity.java").read_text(encoding="utf-8")
    assert "chat command trigger" in acc and "setOf(" in acc \
        and '"[VoiceSelfTest]"' in wc and '"[VoiceLive]"' in wc \
        and "PROBE_TIMEOUT_MS + 1500L" in st, \
        "v8.64 自检口令/反馈包日志白名单/总超时尚未落点"
    kb = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/ai/KeyboardVoiceBubble.kt").read_text(encoding="utf-8")
    sa = (ROOT / "app/src/main/java/ru/queuejw/lumetro/components/core/sidebar/SidebarAccessibilityService.kt").read_text(encoding="utf-8")
    assert "TYPE_INPUT_METHOD" in kb and "dispatchGesture" in kb \
        and "findVoiceShortcut" in kb and "finishVoiceAndSend" in kb \
        and "轻触编辑" in kb and "IME dump" in kb \
        and "KeyboardVoiceBubble.show" in pb and "KeyboardVoiceBubble.hide" in pb \
        and "fun currentInputText" in pb and "fun submitCurrent" in pb \
        and '"[KeyboardVoice]"' in wc and "fun active()" in sa, \
        "v8.65 微信键盘语音大图标/快捷栏语音桥接落点缺失"
    assert "8.67-ime-voice-two-stage" in (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8") \
        and "voice auto-send" in kb and "MODE_AI" in kb \
        and "KeyboardVoiceBubble.show" in nw and "KeyboardVoiceBubble.hide" in nw \
        and 'chip(ctx, "🎤 语音"' not in pb and 'chip(ctx, "🔍 自检"' not in pb \
        and "addView(edit, LinearLayout.LayoutParams(" in pb, \
        "v8.67 两段式语音/询问窗精简/AI 窗键盘联动未落点"
    print("[PASS] 稳定性落点：v8.43 取消竞态 + v8.44 导航 HUD + v8.45 最小距离/按钮优先 + v8.46 键盘/终点/驳回污染 + v8.47 帧同源/设置节流 + v8.48 同名消歧/算子防竞争 + v8.49 暂停询问/横屏同步/日志清理 + v8.50 浏览器识别/暂停新指令/经验库封堵 + v8.51 系统默认浏览器路由 + v8.52 高德 URI 文字直达 + v8.53 输入提示 API/navi 直达/应用内 Key + v8.54 poiid 修复/全链路日志 + v8.55 直达前置到模板截胡之前 + v8.56 pause Event 门控修复 + v8.57 navfast 核验提速 + v8.58 零前置读屏快路径 + v8.59 指示器动画/询问窗美化与语音对话 + v8.60 贴底对齐/自适应高度/搜索键盘补救 + v8.61 ENTER 兜底 + a13n-go 实时语音对话/插话打断 + v8.62 双阶段单麦/回复朗读闭环/常驻语音入口 + v8.63 一键语音自检/离线回退在线 + v8.64 自检口令/反馈包白名单/总超时兜底 + v8.65 微信键盘语音大图标 + v8.66 快捷栏「语音输入」按钮三段式交互 + v8.67 两段式结束即发/询问窗去语音自检并独立输入行/AI 窗键盘联动")


def check_docs():
    g = GRADLE.read_text(encoding="utf-8")
    m = re.search(r'versionName\s*=\s*"([^"]+)"', g)
    assert m, "缺少 versionName"
    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    assert m.group(1).split("-")[0] in readme, "README badge 版本落后于 app/build.gradle.kts"
    print("[PASS] 文档与版本一致性：%s" % m.group(1))


if __name__ == "__main__":
    check_redline()
    check_security()
    check_stability()
    check_docs()
    print("ALL PASS")

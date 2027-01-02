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
    """v8.111 起按真机架构校验：唯一 AI 窗 = WebConsoleActivity，驾驶模式开关在「快捷」tab 快捷键，
    朗读引擎统一为端侧离线 mili-tts 中英双语（模型随 APK 内置并 CRC32 校验复制到 filesDir/mili_cache
    持久缓存，分段背压流式朗读 + 卡滞自愈、6 项声学调节、中英用户发音词典），绿豆 / LtVox /
    英文拼音替换字典全套已清除 + 对话下方逐条朗读/重读按钮。"""
    cd = PY.read_text(encoding="utf-8")
    base = ROOT / "app/src/main/java/ru/queuejw/lumetro"
    def rd(rel):
        return (base / rel).read_text(encoding="utf-8")
    kb = rd("components/core/ai/KeyboardVoiceBubble.kt")
    pb = rd("components/core/ai/PendingStickyBar.kt")
    dm = rd("components/core/ai/DriveModeController.kt")
    mi = rd("components/core/ai/MiliTts.kt")
    ts = rd("components/core/ai/TtsSettingsSheet.kt")
    sp = rd("components/core/ai/AiSpeaker.kt")
    wce = rd("web/WebConsoleActivity.java")
    alp = rd("components/core/sidebar/AppListPanel.kt")
    mili_dir = ROOT / "app/src/main/assets/mili"
    mili_bridge = (mili_dir / "bridge.html").read_text(encoding="utf-8")

    # 1) 废弃 AI 窗/死入口一律不得复现
    for dead in ("ai/AiChatOverlay.kt", "ai/NativeAiChatWindow.kt",
                 "web/WebAiChatWindow.kt", "ai/CodexHubActivity.kt",
                 "ai/pages/CorePages.kt", "ai/pages/ToolPages.kt"):
        assert not (base / dead).exists(), "废弃窗口/界面残留: " + dead
    assert "CodexHubActivity" not in (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")

    spj = rd("web/SlotPanels.java")
    kkb = rd("components/core/sidebar/KeyboardKeyBindings.kt")
    apl = rd("components/core/sidebar/AppListPanel.kt")

    # 2) v8.91: 光条覆盖原生/Web 全部输入区且贴合实际矩形，玻璃虹彩特效升级；
    #    对话/模式 Web 输入框键盘直接发送；驾驶模式切页重弹键盘延续语音
    psb = rd("components/core/ai/PendingStickyBar.kt")
    assert "BIG_BUTTON_ENABLED = true" in kb \
        and "VoiceOverlayDrawable" in kb and "FLAG_NOT_TOUCHABLE" in kb \
        and "iridescent" in kb and "glass.shader" in kb and "waveDown" in kb \
        and "resetVoiceForPageSwitch()" in kb and "ime source changed -> drive voice re-arm" in kb \
        and "override fun inputRect(): Rect?" in psb \
        and "override fun hotRect(): Rect?" in psb \
        and "hideBubbleOnly()" in kb and "hideVisualOnly()" in kb \
        and "monitorActive" in kb and "onLongPress()" in kb \
        and "KeyboardVoiceBubble.bringToFront(true)" in wce \
        and "KeyboardVoiceBubble.bringToFront(true)" in psb \
        and "data-cx-drive-mode" not in wce \
        and "DRIVE_MODE = \"drive_mode\"" in kkb and "isKeepFloatAction" in kkb \
        and "B.DRIVE_MODE ->" in apl and "sc:builtin_drive_mode" in spj \
        and "🚗 驾驶模式" in spj and "driveItem[0].view.setText" in spj \
        and "injectVoiceSubmitHook(view, 0)" in wce and "window.__cxVoiceSubmit" in wce \
        and "aiPromptText" in wce and "aiInputGeometry(int slot" in wce \
        and "Math.round(boxL * d)" in wce and "Math.round(boxT * d)" in wce \
        and "e.closest('.composer')" in wce and "window.__cxPromptRect" in wce \
        and "searchVoiceHost" in wce and "activeSlot == 0 ? searchVoiceHost : aiVoiceHost" in wce \
        and "enterkeyhint','send'" in wce \
        and "restartKeyboardAndDriveVoice(\"switchSlot\")" in wce \
        and "if (PendingStickyBar.isShown()) return@post" not in kb \
        and "else {\n                attachAiVoiceBubble();" in wce \
        and "chatNewSessionOnOpen" in wce and "rotateChatSlotSession(1)" in wce \
        and "localStorage.setItem('cx.slot.sid.1',session)" in wce \
        and "autoSpeak done -> refocus input" in wce \
        and "KeyboardVoiceBubble.autoStartVoice(WebConsoleActivity.this)" in wce \
        and "KeyboardVoiceBubble.hideBubbleOnly()" in wce \
        and "DriveModeController.isDriveMode()" in wce \
        and "DriveModeController.isDriveMode()" in psb \
        and "TYPE_APPLICATION_OVERLAY" in kb \
        and "attachAsChild" not in kb and "attachEntry" not in wce \
        and "aiPanelContent.setPadding(0, 0, 0, reserve)" not in wce, \
        "v8.91 输入区贴合/玻璃虹彩特效/键盘发送/切页续语音未落点"

    # 3) 朗读入口在侧栏汉堡栏，AI 窗自动朗读 + 唯一分流 + mili-tts 双语离线模型内置缓存
    for old in ("components/core/ai/LtVoxTts.kt", "components/core/ai/LvdouTts.kt",
                "components/core/ai/LvdouElocution.kt"):
        assert not (base / old).exists(), "旧 TTS 源码残留: " + old
    for old_asset in ("assets/ltvox", "assets/lvdou",
                      "assets/licenses/ltvox_LICENSE.txt", "assets/licenses/ltvox_NOTICE.txt",
                      "assets/licenses/lvdou_tts_MIT.txt", "assets/licenses/lvdou_tts_MODEL_LICENSE.md"):
        assert not (ROOT / "app/src/main" / old_asset).exists(), "旧 TTS 资源残留: " + old_asset
    for bundled in ("bridge.html", "glue.js", "mili.wasm", "yomi.gguf", "trunk.gguf",
                    "suqing.film.gguf", "linxi.film.gguf", "luchuan.film.gguf",
                    "LICENSE", "NOTICE"):
        assert (mili_dir / bundled).is_file(), "mili-tts 内置资源缺失: " + bundled
    assert "🗣 朗读引擎" in wce and "openTtsSettings()" in wce \
        and "injectAutoSpeakHook(view, 0)" in wce and "injectAutoSpeakHook(web, 0)" in wce \
        and "toggleAutoRead()" in wce and "aiAutoSpeak(String text, String key)" in wce \
        and "AiSpeaker.speak(" in wce and "AiSpeaker.stop(this)" in wce \
        and "injectReadAloudButtons(view, 0)" in wce and "injectReadAloudButtons(web, 0)" in wce \
        and "aiSpeakMessage(String key, String text)" in wce and "aiSpeakState()" in wce \
        and "aiStopSpeak()" in wce and "🔊 重读" in wce and "⏹ 停止" in wce \
        and "ArchivedSessionsSheet" not in wce and "cxArchiveCurrent" not in wce \
        and "📦 归档会话" not in wce \
        and "isExitUserIntent" in psb and "isExitModelReply" in psb \
        and "fallbackToMili" in sp and "LANG_MISSING_DATA" in sp and "armTotalWatchdog" in sp \
        and "AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {}" in (
            (ROOT / "app/src/main/java/ru/queuejw/lumetro/ai/TtsAudioFocus.kt").read_text(encoding="utf-8")
        ) \
        and "ENGINE_MILI" in mi and 'CACHE_DIR = "mili_cache"' in mi \
        and "ensureCache(ctx)" in mi and "crc32(bytes)" in mi and "SAMPLE_RATE = 24000" in mi \
        and "loadDataWithBaseURL" in mi and "WebChromeClient" in mi \
        and "first chunk seq=" in mi and "re-init after failure" in mi \
        and "pcmQueue.offer(ByteArray(0))" in mi \
        and "splitSegments(" in mi and "HIGH_WATER = 96" in mi and "LOW_WATER = 32" in mi \
        and "dispatchSegment(seq)" in mi and "onSegmentDone" in mi and "isPaused" in mi \
        and "window.__miliResume" in mi and "window.__miliCancelFor" in mi \
        and "stallCheck" in mi and "stall detected" in mi and "zeroWrites" in mi \
        and "set_user_dict" in mili_bridge and "pitchRange" in mili_bridge \
        and "DEFAULT_GAIN = 1.5f" in mi and "internal fun applyGain(src: ByteArray, g: Float): ByteArray" in mi \
        and "val data = applyGain(raw, g)" in mi \
        and "setPitchRange" in mi and "setEnRatio" in mi and "setRestScale" in mi and "setDict" in mi \
        and "saveCurrentAsPreset" in mi and "applyPreset" in mi and "deletePreset" in mi \
        and "window.__miliInit" in mili_bridge and "window.__miliSpeak" in mili_bridge \
        and "MiliBridge" in mili_bridge and "mili.read(plain)" in mili_bridge \
        and "MiliTts.setEngine" in ts and "MiliTts.VOICES" in ts \
        and "🌾 米粒 mili-tts · 中英双语" in ts and "调节预设" in ts \
        and "自定义发音词典" in ts and "语调起伏" in ts \
        and "🧪 中英混合测试示例" in ts and "A little bird lived in a tree" in ts, \
        "v8.111 mili-tts 分段背压流式/卡滞自愈/6 项声学调节/词典/CRC32 持久缓存 + 可选外置 Codex CLI 扩展包 + 旧绿豆/LtVox 全清 + 逐条朗读重读按钮未落点"

    # 4) 语音与稳定性核心落点（回收、看门狗、单轮询链、文本端点判停、驾驶模式）
    assert "n.recycle()" in kb and "pollPosted" in kb and "recordWatchdog" in kb \
        and "MIN_TEXT_END_MS" in kb and "PUNCT_SILENCE_DRIVE_MS" in kb \
        and "auto_read_enabled" in dm and "🔊 自动朗读" in pb, \
        "语音大按钮/驾驶模式稳定性落点缺失"

    # 5) 本地编排层关键策略（仅非红线区，缓存 5 符号/2 HTML 零影响）
    assert "_play_goal_intent" in cd and "_is_user_dialog" in cd \
        and "_BACK_NAV_GOAL_RE" in cd and "_ocr_skip_run" in cd \
        and "stale_console_frame" in cd and "media_playing[0] = True" in cd, \
        "本地编排层策略落点缺失"

    # 6) v8.111 可选外置 Codex CLI 扩展包（二进制不进 APK，按需注入）
    ext = (base / "web/CodexCliExtension.kt").read_text(encoding="utf-8")
    bs = (base / "web/BackendService.java").read_text(encoding="utf-8")
    cs = (base / "settings/CodexConsoleSettingsActivity.kt").read_text(encoding="utf-8")
    assert "codex-cli-ext.zip" in ext and "codex-cli-ext" in ext \
        and "CodexCliExtension.ensureOnBoot(this)" in bs \
        and "可选 Codex CLI 扩展包" in cs \
        and (ROOT / "app/src/main/assets/payload/rootfs.gztar").stat().st_size < 30 * 1024 * 1024, \
        "v8.111 外置 Codex CLI 扩展包/轻量 rootfs 落点缺失"

    assert "WebAiChatWindow" not in alp and "aiChatOverlay" not in alp, \
        "AppListPanel 仍残留废弃 AI 窗引用"
    print("[PASS] 稳定性落点：v8.111 mili-tts 端侧双语离线 + 分段背压流式/卡滞自愈 + 6 项调节/词典 + CRC32 持久缓存 + 外置 Codex CLI 注入 + 旧绿豆/LtVox 全清 + 逐条朗读/重读按钮")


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

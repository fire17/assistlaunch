package com.fire17.assistlaunch

/**
 * Known assistants and the activity that opens their voice/assist screen.
 *
 * Package and activity names come from SwitchAI's catalog (github.com/WSTxda/SwitchAI, GPL-3.0,
 * commit 56f48ed). `shizukuActivity` marks the targets that SwitchAI starts only through Shizuku
 * (`am start -n` as shell) because a normal app can't start them (e.g. the Gemini overlay).
 * These are other apps' internal names, so they break when those apps update. Discovery in
 * [AssistantRepository] covers apps that aren't listed here.
 */
object Catalog {
    data class Entry(
        val name: String,
        val pkg: String,
        val activity: String?,
        val shizukuPkg: String? = null,
        val shizukuActivity: String? = null,
    )

    val entries: List<Entry> = listOf(
        Entry("Accio", "com.accio.android.app", "com.accio.android.app.activity.MainActivity"),
        Entry("Alexa", "com.amazon.dee.app", "com.amazon.alexa.voice.ui.VoiceActivity"),
        Entry("Alice", "com.yandex.aliceapp", "com.yandex.aliceapp.ui.MainActivity"),
        Entry("Bixby", "com.samsung.android.bixby.agent", "com.samsung.android.bixby.assistanthome.AssistantHomeLauncherActivity"),
        Entry("Breeno", "com.heytap.speechassist", "com.heytap.speechassist.business.lockscreen.FloatSpeechActivity"),
        Entry("ChatGPT", "com.openai.chatgpt", "com.openai.chatgpt.MainActivity", shizukuPkg = "com.openai.chatgpt", shizukuActivity = "com.openai.voice.assistant.AssistantActivity"),
        Entry("Claude", "com.anthropic.claude", "com.anthropic.claude.mainactivity.AssistantOverlayActivity"),
        Entry("Conduit", "app.cogwheel.conduit", "app.cogwheel.conduit.MainActivity"),
        Entry("Copilot", "com.microsoft.copilot", "com.microsoft.copilotn.MainActivity"),
        Entry("DeepSeek", "com.deepseek.chat", "com.deepseek.chat.MainActivity"),
        Entry("Dicio", "org.stypox.dicio", "org.stypox.dicio.io.input.stt_popup.SttPopupActivity"),
        Entry("Dola", "com.larus.wolf", "com.larus.home.impl.MainActivity"),
        Entry("Doubao", "com.larus.nova", "com.larus.home.impl.MainActivity"),
        Entry("Euria", "com.infomaniak.euria", "com.infomaniak.euria.MainActivity"),
        Entry("Gemini", "com.google.android.apps.bard", "com.google.android.apps.bard.shellapp.BardEntryPointActivity", shizukuPkg = "com.google.android.googlequicksearchbox", shizukuActivity = "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.floaty.activity.FloatyActivity"),
        Entry("Grok", "ai.x.grok", "ai.x.grok.main.GrokActivity"),
        Entry("Home Assistant", "io.homeassistant.companion.android", "io.homeassistant.companion.android.assist.AssistActivity"),
        Entry("Ima", "com.tencent.ima", "com.tencent.ima.AskImaActivity"),
        Entry("Kimi", "com.moonshot.kimichat", "com.moonshot.kimichat.MainActivity"),
        Entry("Kruti", "com.app.krutrim.prod", "com.app.krutrim.presentation.ui.screens.SiliconActivity"),
        Entry("Liner", "com.getliner.liner", "com.getliner.liner.MainActivity"),
        Entry("Lumo", "me.proton.android.lumo", "me.proton.android.lumo.MainActivity"),
        Entry("Luzia", "co.thewordlab.luzia", "co.thewordlab.luzia.ui.activity.launch.LaunchActivity"),
        Entry("Manus", "tech.butterfly.app", "tech.butterfly.app.MainActivity"),
        Entry("Marusya", "ru.mail.search.electroscope", "ru.mail.search.electroscope.ui.activity.AssistantActivity", shizukuPkg = "ru.mail.search.electroscope", shizukuActivity = "ru.mail.search.electroscope.defaultassistant.presentation.keyguard.DefaultAssistantSessionActivity"),
        Entry("Meta", "com.facebook.stella", "com.facebook.stella.main.view.MainActivity"),
        Entry("MiniMax", "com.minimax.ai", "com.xproducer.yingshi.app.MainSplashActivity"),
        Entry("MiroMind", "ai.miromind.app", "com.tanka.npc.ui.activity.LaunchActivity"),
        Entry("Monica", "im.monica.app.monica", "im.monica.app.monica.MainActivity"),
        Entry("Moto", "com.motorola.uxcore", "com.motorola.eldin.overlay.PromptOverlayActivity"),
        Entry("Notion", "notion.id", "notion.local.id.MainActivity"),
        Entry("Oxproxion", "io.github.stardomains3.oxproxion", "io.github.stardomains3.oxproxion.AssistantActivity"),
        Entry("Perplexity", "ai.perplexity.app.android", "ai.perplexity.app.android.assistant.AssistantActivity"),
        Entry("Pi", "ai.inflection.pi", "ai.inflection.pi.MainActivity"),
        Entry("Poe", "com.poe.android", "com.poe.MainActivity"),
        Entry("Qingyan", "com.zhipuai.qingyan", "com.zhipuai.qingyan.MainActivity"),
        Entry("Qwen", "com.tongyi.intl", "ai.qwenlm.chat.android.MainActivity"),
        Entry("Rikka", "me.rerere.rikkahub", "me.rerere.rikkahub.RouteActivity"),
        Entry("Spark", "com.iflytek.spark", "com.iflytek.spark.MainActivity"),
        Entry("StepFun", "cn.yuewen.ywapp", "cn.yuewen.ywapp.MainActivity"),
        Entry("Tianxi", "com.lenovo.menu_assistant", "com.lenovo.menu_assistant.MainActivity"),
        Entry("Ultimate Alexa", "com.customsolutions.android.alexa", "com.customsolutions.android.alexa.MainActivity"),
        Entry("Venice", "com.ai.venice", "com.ai.venice.MainActivity"),
        Entry("Vibe", "ai.mistral.chat", "ai.mistral.chat.MainActivity"),
        Entry("Wenxiaoyan", "com.baidu.newapp", "com.baidu.newapp.home.MainActivity"),
        Entry("XiaoAi", "com.miui.voiceassist", "com.xiaomi.voiceassistant.MiuiVoiceAssistActivity"),
        Entry("Yuanbao", "com.tencent.hunyuan.app.chat", "com.tencent.hunyuan.app.chat.biz.login.v2.HYLoginMainActivity", shizukuPkg = "com.tencent.hunyuan.app.chat", shizukuActivity = "com.tencent.hunyuan.app.chat.biz.chats.conversation.hyvoicecall.HYVoiceCallActivity"),
        Entry("Zapia", "com.brainlogic.zapia", "com.brainlogic.zapia.MainActivity"),
    )
}

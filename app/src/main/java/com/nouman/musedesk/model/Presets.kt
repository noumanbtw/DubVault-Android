package com.nouman.musedesk.model

enum class PresetCategory(val title: String) {
    AGENT("Personal Agents"),
    GLOBAL("Global AI"),
    CHINA("China AI"),
}

data class UrlPreset(
    val label: String,
    val url: String,
    val hint: String,
    val category: PresetCategory,
    /** Suggested accent colour for accounts created from this preset. */
    val colorHex: String,
)

/**
 * Built-in service presets, ported 1:1 from muse-desk's src/constants.ts
 * (Uki1206/muse-desk, MIT) so the Android app offers the same services.
 */
val URL_PRESETS: List<UrlPreset> = listOf(
    // Personal Agents
    UrlPreset("Muse AI", "https://muse.ai", "muse.ai", PresetCategory.AGENT, "#2F5D46"),
    UrlPreset("MuseAI CN", "https://www.museai.cc", "museai.cc", PresetCategory.AGENT, "#537165"),
    UrlPreset("Manus", "https://manus.im", "manus.im", PresetCategory.AGENT, "#3A4FA0"),
    UrlPreset("Genspark", "https://www.genspark.ai", "genspark.ai", PresetCategory.AGENT, "#C8641E"),
    UrlPreset("Coze CN", "https://www.coze.cn", "coze.cn", PresetCategory.AGENT, "#6B4E71"),
    UrlPreset("Coze Global", "https://www.coze.com", "coze.com", PresetCategory.AGENT, "#6B4E71"),
    UrlPreset("Perplexity", "https://www.perplexity.ai", "perplexity.ai", PresetCategory.AGENT, "#4C7C90"),
    UrlPreset("Poe", "https://poe.com", "poe.com", PresetCategory.AGENT, "#A8424A"),

    // Global AI
    UrlPreset("ChatGPT", "https://chatgpt.com", "chatgpt.com", PresetCategory.GLOBAL, "#2F5D46"),
    UrlPreset("Gemini", "https://gemini.google.com", "gemini.google.com", PresetCategory.GLOBAL, "#3A4FA0"),
    UrlPreset("Google AI Studio", "https://aistudio.google.com", "aistudio.google.com", PresetCategory.GLOBAL, "#27407E"),
    UrlPreset("Claude", "https://claude.ai", "claude.ai", PresetCategory.GLOBAL, "#C8641E"),
    UrlPreset("Grok", "https://grok.com", "grok.com", PresetCategory.GLOBAL, "#5B656E"),
    UrlPreset("NotebookLM", "https://notebooklm.google.com", "notebooklm.google.com", PresetCategory.GLOBAL, "#537165"),

    // China AI
    UrlPreset("DeepSeek", "https://chat.deepseek.com", "chat.deepseek.com", PresetCategory.CHINA, "#27407E"),
    UrlPreset("Doubao", "https://www.doubao.com/chat/", "doubao.com", PresetCategory.CHINA, "#4C7C90"),
    UrlPreset("Tongyi Qianwen", "https://tongyi.aliyun.com/qianwen/", "tongyi.aliyun.com", PresetCategory.CHINA, "#6B4E71"),
    UrlPreset("Qwen Chat", "https://chat.qwen.ai", "chat.qwen.ai", PresetCategory.CHINA, "#6B4E71"),
    UrlPreset("Kimi", "https://kimi.moonshot.cn", "kimi.moonshot.cn", PresetCategory.CHINA, "#5B656E"),
    UrlPreset("Tencent Yuanbao", "https://yuanbao.tencent.com", "yuanbao.tencent.com", PresetCategory.CHINA, "#2F5D46"),
    UrlPreset("ChatGLM", "https://chatglm.cn", "chatglm.cn", PresetCategory.CHINA, "#3A4FA0"),
    UrlPreset("ERNIE Bot", "https://yiyan.baidu.com", "yiyan.baidu.com", PresetCategory.CHINA, "#A8424A"),
    UrlPreset("MiniMax Agent", "https://agent.minimaxi.com", "agent.minimaxi.com", PresetCategory.CHINA, "#DC7C29"),
)

fun presetByLabel(label: String?): UrlPreset? =
    URL_PRESETS.firstOrNull { it.label == label }

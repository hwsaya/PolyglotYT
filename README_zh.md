# PolyglotYT

[English](README.md) | [简体中文](README_zh.md) | [日本語](README_ja.md) | [한국어](README_ko.md) | [Español](README_es.md) | [Français](README_fr.md) | [Deutsch](README_de.md) | [Русский](README_ru.md)

PolyglotYT 是 YouTube 安卓应用的 Xposed 模块，提供沉浸式双语字幕翻译体验。

> 这是 [Dr-TSNG/PolyglotYT](https://github.com/Dr-TSNG/PolyglotYT) 的自定义分支，目标是让字幕翻译更便宜、更可靠。

## 功能

- 为 YouTube 字幕提供双语翻译显示。
- 支持三种字幕显示模式：原文在上、译文在上、仅译文。
- 根据 YouTube 里选择的字幕语言自动检测源语言。
- 在 YouTube 设置里增加 PolyglotYT 配置入口。
- 在播放器 CC 按钮旁增加沉浸式翻译快捷开关。
- 支持以下翻译服务：
  - YouTube 评论翻译（Google）
  - Microsoft Edge 翻译（无需密钥，可选 Azure F0 备用）
  - OpenAI 兼容接口

## 自定义功能

### 翻译引擎

- 批量调用 OpenAI 兼容接口翻译（带上下文），外加本地 SQLite 缓存（按指纹区分）。
- 可见字幕走紧急通道立即翻译，后台预取补齐其余部分。
- Token 用量统计、每日 Token 预算、模型预设、自定义 Temperature、术语表。

### 可靠性

- 批量漏翻的行先用小批量重试一次，仍漏的再逐句补翻。
- 模型返回的 JSON 容错解析（编号格式、包装对象、数组都能认）。
- 失败冷却，过期请求按代次取消。

### 语言处理

- "不翻译的语言"列表（填一个 `zh` 就覆盖全部中文变体）。
- 轨道没有语言信息时自动检测源语言（按文字脚本 + 停用词）。
- 与目标语言相同的视频自动停止翻译。
- 自动翻译的字幕轨会按原语言跳过（比如中文音频配了英文自动生成字幕，就不翻了）。

### 播放

- 拖动进度条不再触发翻译请求，停稳约 600 毫秒后才继续翻译。

### 隐私

- 导出配置时会去掉 API 密钥（导入时保留你已有的密钥）。

## 支持的版本

- Android 9.0 及以上，最低 SDK 28。
- Xposed 框架：支持 libxposed API 101 及以上。
- YouTube：已在 21.31.525 版本上测试。

// 跨 webview 边界传递的影片元数据。
//
// 本机 player 的右侧详情面板需要影片标题/简介、季 tabs、集数列表、
// 多源切换。后端契约和前端类型已经存在，但 Rust 单独再调一遍后端
// 既费工又会和前端的鉴权/state 失去同步。所以前端在用户点「播放」
// 时把已加载的 movie 详情拍扁成下面这些 struct 一起 invoke 过来，
// Rust 只负责显示——不主动拉数据。
//
// `serde(rename_all = "camelCase")` 是因为 Tauri/serde 默认期待
// snake_case，但前端是 camelCase 的 TS 对象。

#[derive(Debug, Clone, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MovieMeta {
    pub id: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub original_title: Option<String>,
    #[serde(default)]
    pub year: Option<i32>,
    #[serde(default)]
    pub overview: Option<String>,
    #[serde(default, alias = "resources")]
    pub resources: Vec<ResourceMeta>,
    /// 后端 groups.seasons 的精简版：用来渲染顶部 「第 1 季 / 第 2 季」 tab
    /// 行 + 用 resource_ids 过滤集数。空就当单季处理。
    #[serde(default)]
    pub seasons: Vec<SeasonMeta>,
}

#[derive(Debug, Clone, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SeasonMeta {
    pub season: i32,
    #[serde(default)]
    pub display_title: String,
    #[serde(default)]
    pub resource_ids: Vec<String>,
    /// false = 该季资源还没取，切到该季时再向 webview 请求。
    #[serde(default = "default_true")]
    pub loaded: bool,
}

fn default_true() -> bool {
    true
}

/// webview 按季补发的资源。
#[derive(Debug, Clone, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SeasonResources {
    #[serde(default)]
    pub resource_ids: Vec<String>,
    #[serde(default)]
    pub resources: Vec<ResourceMeta>,
}

impl MovieMeta {
    /// 并入按季取回的资源。已有条目保留不动，它们可能带有播放中刚绑定的字幕。
    pub fn merge_season(&mut self, season: i32, data: SeasonResources) {
        for resource in data.resources {
            if !self.resources.iter().any(|r| r.id == resource.id) {
                self.resources.push(resource);
            }
        }
        if let Some(entry) = self.seasons.iter_mut().find(|s| s.season == season) {
            entry.resource_ids = data.resource_ids;
            entry.loaded = true;
        }
    }
}

#[derive(Debug, Clone, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ResourceMeta {
    pub id: String,
    /// 直接可播放的 stream URL（前端已经走过 getStreamUrl 转换）。
    /// 切源时 Rust 直接用它 loadfile，不需要再问前端。
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub filename: String,
    #[serde(default)]
    pub display_label: Option<String>,
    #[serde(default)]
    pub episode_title: Option<String>,
    #[serde(default)]
    pub quality_label: Option<String>,
    #[serde(default)]
    pub size_bytes: Option<u64>,
    /// 存储后端名称（"bilibili" / "115 网盘"），渲染成显眼填色 badge —
    /// 与 web Player.tsx 1931-1933 行的 storage_source.name chip 一致。
    #[serde(default)]
    pub storage_source: Option<String>,
    /// Episode number when the resource is part of a season; `None` for
    /// movies and one-off content. The webview computes this from
    /// `resource_info.display.episode` etc — we just consume the result.
    #[serde(default)]
    pub episode: Option<String>,
    /// Season number when applicable (1-indexed). `None` for standalone
    /// movies.
    #[serde(default)]
    pub season: Option<i32>,
    /// Pre-flattened technical badges (resolution / codec / HDR / Atmos
    /// / source) so the panel doesn't need to walk into media_info.
    #[serde(default)]
    pub badges: Vec<String>,
    /// Subtitles attached to this resource. Pre-resolved to absolute URLs
    /// by the webview (via `resolveAssetUrl`); Rust just feeds the URL to
    /// `mpv sub-add` when the user picks one. Empty vec is fine — the
    /// subtitle dropdown will still offer "关闭字幕" plus any internal
    /// tracks mpv discovers from the container.
    #[serde(default)]
    pub subtitles: Vec<SubtitleMeta>,
    /// 后端标记支持云端转码（按字段判断，不按网盘名）。HUD 据此画清晰度菜单。
    #[serde(default)]
    pub cloud_transcode: bool,
    /// 已获取的画质档位，每档一个绝对 stream-transcoded URL。启动时为空，
    /// 用户第一次打开清晰度菜单时由 qualities.rs 获取，只在本次播放窗口内有效。
    #[serde(default)]
    pub qualities: Vec<QualityMeta>,
}

/// 一档云端转码画质。对应前端 NativeQualityMeta / 后端
/// streaming-qualities items[]。切档时 Rust 直接用 url loadfile，
/// 保留当前播放进度（区别于换集的从头播放）。
#[derive(Debug, Clone, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QualityMeta {
    /// low / normal / high / super / 2k / 4k
    pub resolution: String,
    /// 展示名（LD / HD / FHD / 4K 等）；缺省时 UI 退到 resolution。
    #[serde(default)]
    pub label: Option<String>,
    /// 该档位的绝对播放 URL（已拼好后端地址与播放票据）。
    pub url: String,
}

#[derive(Debug, Clone, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubtitleMeta {
    pub id: String,
    pub url: String,
    #[serde(default)]
    pub label: Option<String>,
    /// 后端 1.21+ 新增：来源 release 标题（去扩展名），比 label/filename 更可读。
    /// UI 展示优先用 display_name，缺失再退到 label / format / id。
    #[serde(default)]
    pub display_name: Option<String>,
    /// File extension hint ("srt" / "ass" / "vtt" ...). Optional — mpv
    /// sniffs the format itself, this is just for the dropdown label.
    #[serde(default)]
    pub format: Option<String>,
    #[serde(default)]
    pub is_default: bool,
    /// 以下为「字幕菜单详细信息」展示字段（仿详情页字幕管理）。后端
    /// playback.subtitles[] 已带，webview 拍扁透传。缺失为 None / 不展示。
    /// 可读语言标签（"简体中文" / "English"）。
    #[serde(default)]
    pub language: Option<String>,
    /// sidecar / online_bound / manual_upload。
    #[serde(default)]
    pub source: Option<String>,
    /// 在线来源站点名（"SubHD" / "SrtKu"），仅 online_bound 有。
    #[serde(default)]
    pub provider_name: Option<String>,
    /// 网页播放器是否兼容；Some(false) 时（PGS/SUP 等）UI 标「不兼容」。
    #[serde(default)]
    pub web_player_supported: Option<bool>,
}

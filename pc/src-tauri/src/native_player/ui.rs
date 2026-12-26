// CyberStream PC native player · egui HUD.
//
// Drawn ON TOP of the libmpv frame in the same default framebuffer.
// Order per frame (driven by mod.rs):
//   1. mpv_render_context_render → fills FBO 0 with the video frame
//   2. egui paint pass → blends transport bar + top bar over the same
//      FBO 0 (alpha-blended; non-control areas have alpha=0 so video
//      shows through)
//   3. SwapBuffers
//
// Implementation notes:
//   - egui_glow's `Painter` needs a `glow::Context`, which we build once
//     from PlayerWindow::get_proc_address.
//   - egui takes `RawInput` (mouse/keyboard/time) per frame and gives
//     back a list of `ClippedPrimitive` to draw plus a `PlatformOutput`
//     (cursor shape etc) we can ignore for M3.2.
//   - Visual tone matches the React PcPlayer: black overlay strips with
//     #22d3ee (cyan) accents. Auto-hide after 3s of mouse stillness is
//     M3.3 — for M3.2 the HUD is always visible to make sure controls
//     work first.

use std::sync::Arc;

use egui::{Color32, FontData, FontDefinitions, FontFamily, Pos2, Rect, Stroke, Vec2};
use egui_glow::Painter;

use crate::native_player::controller::{Action, OnlineCandidate, PlayerState, SearchPhase};
use crate::native_player::window::PlayerWindow;

/// Segoe Fluent Icons (Win11) / Segoe MDL2 Assets (Win10) 的 Unicode 私有
/// 区码点。这两个字体把媒体控件图标作为单个字符放在 PUA (E000–F8FF) 里，
/// 把对应字符喂给 painter.text 就能渲染出 Material 风格的图标。
///
/// 字体加载在 load_cjk_fonts 里把 SegoeIcons.ttf / segmdl2.ttf 加进
/// proportional family 的 fallback 链，所以下面这些 char 在没装这两个
/// 字体的系统上会回退到 □（很罕见——Win10/Win11 默认就有）。
mod icons {
    pub const PREVIOUS: &str = "\u{E892}";   // Previous (上一集)
    pub const NEXT: &str = "\u{E893}";       // Next (下一集)
    pub const PLAY: &str = "\u{E768}";       // Play
    pub const PAUSE: &str = "\u{E769}";      // Pause
    pub const VOLUME: &str = "\u{E767}";     // Volume
    pub const MUTE: &str = "\u{E74F}";       // Mute
    pub const FULLSCREEN: &str = "\u{E740}"; // FullScreen（Segoe Fluent 标准全屏：四角向外箭头）
    pub const BACK_TO_WINDOW: &str = "\u{E73F}"; // BackToWindow（与 FullScreen 配对的还原）
    pub const SUBTITLE: &str = "\u{ED1E}";   // ClosedCaption
    pub const AUDIO: &str = "\u{E8D6}";      // Audio
    pub const SPEED: &str = "\u{EC4A}";      // Speed (FastForward 兜底备选)
    pub const DELETE: &str = "\u{E74D}";     // Delete (垃圾桶)
    pub const SETTINGS: &str = "\u{E713}";   // Settings (齿轮)
    pub const SOURCES: &str = "\u{E81E}";    // MapLayers（叠层，切换片源）
}

pub struct Hud {
    ctx: egui::Context,
    glow: Arc<glow::Context>,
    painter: Painter,
    raw_input: egui::RawInput,
    /// epoch for `predicted_dt`/animation timing
    start: std::time::Instant,
    /// Last instant the mouse moved or clicked. Drives "鼠标静止 3s 隐藏
    /// HUD 全部控件" — PotPlayer-style auto-hide. Initialised to now()
    /// so the HUD is visible at startup.
    last_mouse_activity: std::time::Instant,
    /// Cached visibility of bottom bar / right panel from the last paint.
    /// 主循环用这个去推导 mpv 的 video-margin-ratio-* —— 让视频画面
    /// 自己腾出底栏/右栏区域，避免硬叠在视频上盖住字幕。
    last_hud_visible: bool,
    last_panel_visible: bool,
    /// 在线字幕搜索面板的"输入框 buffer"。state.online_search_query 是
    /// 主循环消化 RunSubtitleSearch 后写入的"已提交关键词"；输入框还在
    /// 编辑状态时的实时文本必须 UI 自己 cache 一份。第一次打开搜索面板
    /// 时同步 state.online_search_query 进来；用户按回车/搜索按钮再
    /// 通过 Action 推回去。
    search_query_buf: String,
    /// 上一帧 online_search_open 的值——用于检测「刚刚打开」事件，
    /// 同步 buf 一次。
    search_open_prev: bool,
    /// 上次实际作为「mouse activity」处理的鼠标坐标。Win32 WM_MOUSEMOVE
    /// 在窗口 hover 期间会以同一坐标反复触发（焦点切换、亚像素抖动、
    /// 鼠标 capture 进出等），导致 last_mouse_activity 不停被刷新——
    /// 全屏后 HUD 即便用户没动鼠标也每隔几秒就弹出来。这里 cache 上次
    /// 坐标，下一次 PointerMoved 必须比上次坐标偏移超过阈值才算 activity。
    last_activity_pos: Option<(f32, f32)>,
}

impl Hud {
    /// Build a glow Context from the wgl one currently current on this
    /// thread, then construct an egui_glow Painter on top of it. Must
    /// be called AFTER `PlayerWindow::create`.
    pub fn new() -> Result<Self, String> {
        let glow_ctx = unsafe {
            glow::Context::from_loader_function(|s| {
                PlayerWindow::get_proc_address(s)
            })
        };
        let glow_arc = Arc::new(glow_ctx);
        let painter = Painter::new(glow_arc.clone(), "", None, false)
            .map_err(|e| format!("egui_glow Painter: {e}"))?;

        let ctx = egui::Context::default();
        // Load custom theme — black overlay + cyan accents to match the
        // React PcPlayer look.
        ctx.set_visuals(make_theme());
        // egui's default font set has no CJK glyphs, so Chinese labels
        // render as boxes. Pull a system CJK font and stick it at the
        // front of both font families.
        if let Some(fonts) = load_cjk_fonts() {
            ctx.set_fonts(fonts);
        }

        Ok(Self {
            ctx,
            glow: glow_arc,
            painter,
            raw_input: egui::RawInput::default(),
            start: std::time::Instant::now(),
            last_mouse_activity: std::time::Instant::now(),
            last_hud_visible: true,
            last_panel_visible: true,
            search_query_buf: String::new(),
            search_open_prev: false,
            last_activity_pos: None,
        })
    }

    /// Update the input state for the next frame. mod.rs's window
    /// message loop fills these via `push_event`.
    pub fn update_screen_size(&mut self, w: i32, h: i32) {
        let size = Vec2::new(w as f32, h as f32);
        self.raw_input.screen_rect = Some(Rect::from_min_size(Pos2::ZERO, size));
    }

    pub fn push_event(&mut self, ev: egui::Event) {
        self.raw_input.events.push(ev);
    }

    pub fn set_modifiers(&mut self, m: egui::Modifiers) {
        self.raw_input.modifiers = m;
    }

    /// Build & paint the HUD for one frame. Returns the queued actions
    /// the caller should apply to libmpv (toggle pause, seek, volume).
    pub fn paint(&mut self, state: &PlayerState, screen_w: i32, screen_h: i32) -> Vec<Action> {
        // Fill out the rest of the RawInput.
        self.raw_input.time = Some(self.start.elapsed().as_secs_f64());
        self.update_screen_size(screen_w, screen_h);

        // 决定右侧面板是否显示：
        //   - 非全屏：永远显示，跟底栏一起常驻
        // 决定面板/底栏的显示：
        //   - 非全屏：两者常驻
        //   - 全屏：右侧面板永久隐藏；底栏 3s 鼠标活动后显示
        //   全屏下用户跳集走底栏的上一集 / 下一集，跨集跳转可退全屏。
        //   把面板砍掉以后，互斥逻辑、悬停粘性、Area 浮层全部消失，鼠标
        //   到右边沿不会再触发任何东西，体验跟 PotPlayer 沉浸态一致。
        let mut latest_mouse_pos: Option<(f32, f32)> = None;
        let mut had_mouse_activity = false;
        // 阈值：移动超过 2 像素才算"用户真的动了鼠标"。Win32 WM_MOUSEMOVE
        // 会以同一坐标重复触发（焦点切换、其他窗口重绘、capture 进出、
        // 亚像素抖动），不过滤的话全屏 HUD 会被这些事件不断"唤醒"，看
        // 起来像每隔几秒自己弹一下。2px 抗了亚像素抖动，又不会真把人为
        // 滑动的小幅度滤掉。
        const MOVE_EPS: f32 = 2.0;
        for ev in &self.raw_input.events {
            match ev {
                egui::Event::PointerMoved(p) => {
                    latest_mouse_pos = Some((p.x, p.y));
                    let moved = match self.last_activity_pos {
                        None => true,
                        Some((lx, ly)) => {
                            (p.x - lx).abs() > MOVE_EPS || (p.y - ly).abs() > MOVE_EPS
                        }
                    };
                    if moved {
                        had_mouse_activity = true;
                        self.last_activity_pos = Some((p.x, p.y));
                    }
                }
                egui::Event::PointerButton { .. } | egui::Event::MouseWheel { .. } => {
                    had_mouse_activity = true;
                }
                _ => {}
            }
        }
        if had_mouse_activity {
            self.last_mouse_activity = std::time::Instant::now();
        }
        let _ = latest_mouse_pos;

        let hud_active_recent =
            self.last_mouse_activity.elapsed() < std::time::Duration::from_millis(3000);

        let (hud_visible, panel_visible) = if state.fullscreen {
            (hud_active_recent, false)
        } else {
            (true, true)
        };
        self.last_hud_visible = hud_visible;
        self.last_panel_visible = panel_visible;

        let raw_input = std::mem::take(&mut self.raw_input);

        // 把搜索 buf "借出来"——闭包要借 self.ctx 做 mut，但同时也想动 buf；
        // mem::take 拿走后 run 完成再写回，绕开二次借用。
        // search_open_prev 同理：进闭包前快照，闭包内做 newly_opened 判断后
        // 写回。
        let mut buf = std::mem::take(&mut self.search_query_buf);
        let prev_open = self.search_open_prev;

        let mut actions = Vec::new();
        let output = self.ctx.run(raw_input, |ctx| {
            draw_ui(
                ctx,
                state,
                panel_visible,
                hud_visible,
                &mut actions,
                &mut buf,
                prev_open,
            );
        });

        // 写回 buf + 同步 search_open_prev。
        self.search_query_buf = buf;
        self.search_open_prev = state.online_search_open;

        let pixels_per_point = self.ctx.pixels_per_point();
        let primitives = self.ctx.tessellate(output.shapes, pixels_per_point);

        self.painter.paint_and_update_textures(
            [screen_w as u32, screen_h as u32],
            pixels_per_point,
            &primitives,
            &output.textures_delta,
        );

        actions
    }

    /// Hand egui_glow's underlying GL context out so the frame loop can
    /// reset state between egui's paint and mpv's next render.
    pub fn glow(&self) -> &Arc<glow::Context> {
        &self.glow
    }

    /// Bottom bar visibility from the most recent paint. Frame loop
    /// reads this to tell mpv how much bottom margin to reserve so
    /// burned-in subtitles aren't covered by the control strip.
    pub fn hud_visible(&self) -> bool {
        self.last_hud_visible
    }

    /// Right-side panel visibility from the most recent paint. Same
    /// purpose as `hud_visible` but for the horizontal axis.
    pub fn panel_visible(&self) -> bool {
        self.last_panel_visible
    }

    /// Popup buttons must consume rapid repeat clicks instead of toggling video fullscreen.
    pub fn popup_open(&self) -> bool {
        self.ctx.data(|data| ["pc_settings_panel_open", "pc_subtitle_panel_open", "pc_audio_panel_open", SOURCE_PANEL]
            .iter().any(|key| data.get_temp::<bool>(egui::Id::new(*key)).unwrap_or(false)))
    }

    /// Free GL resources before the GL context goes away.
    pub fn destroy(mut self) {
        self.painter.destroy();
        // glow::Context drops on its own; we hold no extra GL state.
        drop(self.glow);
    }
}

// ---- HUD layout ----------------------------------------------------------

/// 右侧详情面板宽度：1280→280, 1920→350 线性插值，用 paint() 提前
/// 算出来好确认 reveal 区域的左沿。pub 是为了 mod.rs 在判断双击命中
/// 区域时能复用同一份逻辑。
pub fn side_panel_width(screen_w: f32) -> f32 {
    if screen_w <= 1280.0 {
        280.0
    } else if screen_w >= 1920.0 {
        350.0
    } else {
        280.0 + (screen_w - 1280.0) * (350.0 - 280.0) / (1920.0 - 1280.0)
    }
}

fn draw_ui(
    ctx: &egui::Context,
    state: &PlayerState,
    panel_visible: bool,
    hud_visible: bool,
    actions: &mut Vec<Action>,
    search_buf: &mut String,
    search_open_prev: bool,
) {
    let cyan = Color32::from_rgb(0x22, 0xd3, 0xee);
    // 注意：egui 的 Color32 是「预乘 alpha」存储，但我们以「带透明度的常规 RGBA」
    // 思维写颜色——所以一律用 from_rgba_unmultiplied 让 egui 自己去乘。如果用
    // from_rgba_premultiplied 写 (255,255,255,12) 这种 R/G/B 远大于 alpha 的值，
    // egui 会按非法预乘色去 blend，结果是「整面板亮成纯白」。
    let panel_bg = Color32::from_rgba_unmultiplied(10, 12, 16, 245);

    // 加载失败横幅：mpv 报 END_FILE(ERROR) 时 state.last_error 有值（401/404/
    // 断网等）。独立 Area 居中浮在视频上，不受 hud_visible / 全屏隐藏影响——
    // 失败信息要常驻直到用户换源重试（SwitchResource/SwitchQuality 时清空）。
    // 解决「加载失败黑屏无任何反馈」，代托管 mpv 无 cookie 401 是最高频来源。
    if let Some(err) = state.last_error.as_deref() {
        let red = Color32::from_rgb(0xef, 0x44, 0x44);
        egui::Area::new(egui::Id::new("load_error_banner"))
            .anchor(egui::Align2::CENTER_CENTER, egui::vec2(0.0, -40.0))
            .order(egui::Order::Foreground)
            .show(ctx, |ui| {
                egui::Frame {
                    fill: Color32::from_rgba_unmultiplied(20, 8, 8, 235),
                    stroke: egui::Stroke::new(1.4, red),
                    corner_radius: egui::CornerRadius::same(10),
                    inner_margin: egui::Margin::symmetric(20, 16),
                    shadow: egui::epaint::Shadow::NONE,
                    ..Default::default()
                }
                .show(ui, |ui| {
                    ui.vertical_centered(|ui| {
                        ui.label(
                            egui::RichText::new("播放失败")
                                .color(red)
                                .size(15.0)
                                .strong(),
                        );
                        ui.add_space(4.0);
                        ui.label(
                            egui::RichText::new(err)
                                .color(Color32::from_gray(210))
                                .size(12.0),
                        );
                        ui.add_space(2.0);
                        ui.label(
                            egui::RichText::new("可在右侧重新选择资源 / 清晰度重试")
                                .color(Color32::from_gray(140))
                                .size(11.0),
                        );
                    });
                });
            });
    }


    // 右侧详情面板：窗口模式常驻；全屏时仅在鼠标靠右才显示。
    let screen_w = ctx.screen_rect().width();
    let panel_w = side_panel_width(screen_w);

    // 右侧详情面板：仅在非全屏时显示。
    //   全屏沉浸态把右侧面板砍掉了 ——
    //     · 跨集跳转走底栏的上一集 / 下一集，跳跃多集请退全屏
    //     · 互斥/悬停粘性/Area vs SidePanel 双模式全部消失，鼠标到右边不再
    //       触发任何东西，体验跟 PotPlayer 沉浸态一致
    //   video-margin-ratio-right 在 mod.rs 里只跟非全屏的 panel_w 同步；
    //   全屏永远 0，视频铺满。
    if !state.fullscreen {
        let _ = panel_visible; // panel_visible 永远 true，仅占位别 unused
        egui::SidePanel::right("details_panel")
            .resizable(false)
            .exact_width(panel_w)
            .frame(egui::Frame {
                fill: panel_bg,
                inner_margin: egui::Margin::same(0),
                stroke: egui::Stroke::new(
                    1.0,
                    Color32::from_rgba_unmultiplied(255, 255, 255, 18),
                ),
                ..Default::default()
            })
            .show_separator_line(false)
            .show(ctx, |ui| {
                draw_details_panel(ui, state, actions, cyan);
            });
    }

    // 底栏：进度条 + 时间 + 播放/全屏 + 缓冲提示。鼠标静止 3s 后整体隐藏。
    if hud_visible {
        // 把底栏「背板」做成上下渐变（顶部透明 → 底部 0.85 黑），让进度条
        // 上沿无缝融入视频，去掉那种"控件块硬贴在画面上"的违和感。
        // egui::Frame.fill 只能纯色，要渐变得自己 Painter 涂——这里用上方
        // 80px 高的 transparent→bg 渐变带 + 底部纯色面板拼出来。
        let bar_h: f32 = 96.0; // 整个底栏目视高度（含 fade）
        let panel_top = ctx.screen_rect().bottom() - bar_h;
        let fade_top = panel_top - 36.0; // 再往上拉 36px 做柔光过渡
        let painter_bg = ctx.layer_painter(egui::LayerId::new(
            egui::Order::Background,
            egui::Id::new("bottom_fade"),
        ));
        // 顶部柔光过渡：从全透明到 0.55 黑（不要一上来就 0.9，看着特别闷）。
        // SidePanel 已经把 central area 收窄了，但这层 fade 用 LayerId::Background
        // 直接画屏幕坐标——所以面板可见时手动把 fade 切到面板左沿，不让
        // 半透明黑色横穿到面板下方。
        let fade_right = if panel_visible {
            ctx.screen_rect().right() - panel_w
        } else {
            ctx.screen_rect().right()
        };
        for i in 0..18 {
            let t = i as f32 / 17.0;
            let y0 = fade_top + (panel_top - fade_top) * t;
            let y1 = fade_top + (panel_top - fade_top) * ((i as f32 + 1.0) / 17.0);
            let a = (t * 140.0).round() as u8;
            painter_bg.rect_filled(
                egui::Rect::from_min_max(
                    egui::pos2(0.0, y0),
                    egui::pos2(fade_right, y1),
                ),
                egui::CornerRadius::ZERO,
                Color32::from_rgba_unmultiplied(0, 0, 0, a),
            );
        }

        egui::TopBottomPanel::bottom("bottom_bar")
        .frame(egui::Frame {
            fill: Color32::from_rgba_unmultiplied(4, 8, 14, 235),
            inner_margin: egui::Margin {
                left: 28,
                right: 28,
                top: 10,
                bottom: 14,
            },
            stroke: egui::Stroke::NONE,
            ..Default::default()
        })
        .show_separator_line(false)
        .show(ctx, |ui| {
            // ── 第 1 行：横跨整宽的赛博进度条 ──────────────────────────────
            // 用 Painter 自己画：底部低亮度青色凹槽 + 顶部高亮 trail + 菱形把手 +
            // 顶部辉光晕，符合赛博风。Slider widget 自带的小灰球太朴素。
            draw_progress_bar(ui, state, actions, cyan);

            ui.add_space(4.0);
            ui.horizontal(|ui| {
                ui.label(
                    egui::RichText::new(format_time(state.time_pos))
                        .color(Color32::WHITE)
                        .monospace()
                        .size(12.0),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    ui.label(
                        egui::RichText::new(format_time(state.duration))
                            .color(Color32::from_gray(170))
                            .monospace()
                            .size(12.0),
                    );
                    if state.buffering {
                        ui.add_space(8.0);
                        ui.label(
                            egui::RichText::new("● 缓冲中")
                                .color(cyan)
                                .size(11.5),
                        );
                    }
                });
            });

            ui.add_space(8.0);

            // ── 第 2 行：左边播控 / 中间弹性 / 右边菜单 ─────────────────────
            ui.horizontal(|ui| {
                let (prev_target, next_target) = derive_prev_next(state);

                // 上一集 — 圆形 ghost
                draw_ghost_circle(ui, icons::PREVIOUS, "上一集", prev_target.is_some(), cyan, || {
                    if let Some((id, url)) = prev_target.clone() {
                        actions.push(Action::SwitchResource { id, url });
                    }
                });
                ui.add_space(6.0);

                // 主控播放/暂停 — 实心青色大圆，赛博焦点
                draw_primary_circle(
                    ui,
                    if state.paused { icons::PLAY } else { icons::PAUSE },
                    cyan,
                    || actions.push(Action::TogglePause),
                );
                ui.add_space(6.0);

                // 下一集
                draw_ghost_circle(ui, icons::NEXT, "下一集", next_target.is_some(), cyan, || {
                    if let Some((id, url)) = next_target.clone() {
                        actions.push(Action::SwitchResource { id, url });
                    }
                });
                ui.add_space(14.0);

                // 音量：图标按钮（mute 切换）+ 紧凑小滑条
                let vol_glyph = if state.muted || state.volume <= 0.5 {
                    icons::MUTE
                } else {
                    icons::VOLUME
                };
                draw_ghost_circle(ui, vol_glyph, "静音切换", true, cyan, || {
                    actions.push(Action::ToggleMute);
                });
                ui.add_space(4.0);
                let mut vol = state.volume.clamp(0.0, 100.0);
                // egui::Slider 默认把"知"画成白色描边圆，跟整套青色赛博风
                // 不搭。这里用 scope 局部覆盖 widgets.inactive/hovered/active
                // 的 bg_fill + fg_stroke + bg_stroke，让 knob 变成实心青球；
                // scope 退出 style 自动还原，不影响后面控件。
                // egui 用 active visuals 画"正在被 drag"的 knob、用 hovered
                // 画 hover 态、其他时候用 inactive；三态都得改否则会闪白。
                let vol_resp = ui.scope(|ui| {
                    let v = &mut ui.style_mut().visuals.widgets;
                    let cyan_solid = cyan;
                    let cyan_dim = Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 200);
                    let no_stroke = egui::Stroke::NONE;
                    for state_ref in [&mut v.inactive, &mut v.hovered, &mut v.active] {
                        state_ref.bg_fill = cyan_solid;
                        state_ref.weak_bg_fill = cyan_solid;
                        // bg_stroke 是 Slider knob 的描边；置 NONE 让圆变实心。
                        state_ref.bg_stroke = no_stroke;
                        // fg_stroke 决定 trailing_fill 那段填充条的颜色 + Slider
                        // 轨道线条；统一青色保证 trail 跟 knob 同色融为一体。
                        state_ref.fg_stroke = egui::Stroke::new(2.0, cyan_dim);
                    }
                    ui.add_sized(
                        egui::vec2(110.0, 16.0),
                        egui::Slider::new(&mut vol, 0.0..=100.0)
                            .show_value(false)
                            .trailing_fill(true),
                    )
                }).inner;
                if vol_resp.changed() {
                    actions.push(Action::SetVolume(vol));
                }

                // 右对齐：设置 / 字幕 / 音轨 / 片源（剧集多源时）/ 全屏（倍速已并入设置面板）
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let fs_glyph = if state.fullscreen {
                        icons::BACK_TO_WINDOW
                    } else {
                        icons::FULLSCREEN
                    };
                    draw_chip_button(
                        ui,
                        fs_glyph,
                        cyan,
                        state.fullscreen,
                        || actions.push(Action::ToggleFullscreen),
                    );
                    ui.add_space(6.0);
                    draw_settings_menu(ui, state, actions, cyan);
                    ui.add_space(6.0);
                    draw_audio_menu(ui, state, actions, cyan);
                    ui.add_space(6.0);
                    draw_subtitle_menu(ui, state, actions, cyan);
                    draw_source_menu(ui, state, actions, cyan);
                    // 清晰度菜单：仅云转码资源才画，档位在打开菜单时获取。
                    // 普通资源不显示。
                    if state
                        .current_resource()
                        .map(|r| r.cloud_transcode)
                        .unwrap_or(false)
                    {
                        ui.add_space(6.0);
                        draw_resolution_menu(ui, state, actions, cyan);
                    }
                });
            });
        });
    }

    // 在线字幕搜索面板：覆盖在所有 HUD 之上，独立于 hud_visible（即使
    // 鼠标静止也保持显示——用户正在操作，不能突然消失）。
    if state.online_search_open {
        // 第一次打开：用 state 里主循环已经填好的关键词初始化 buf。
        if !search_open_prev {
            search_buf.clear();
            search_buf.push_str(&state.online_search_query);
        }
        draw_subtitle_search_window(ctx, state, actions, cyan, search_buf);
    }

    let _ = Stroke::NONE;
}

/// 派生上下集目标。规则：
///   - 取 state.movie.seasons 中匹配 active_season（或 current_resource 所在
///     season，再或 seasons[0]）的那一组 resource_ids
///   - 在该组里找 current_resource_id 的位置
///   - 前面一项 → 上一集；后面一项 → 下一集
///   - 找不到（电影、单文件、首集/末集）→ None
/// 返回值统一是 Option<(id, url)>，方便 HUD 直接派发 SwitchResource。
pub fn derive_prev_next(state: &PlayerState) -> (Option<(String, String)>, Option<(String, String)>) {
    let movie = match &state.movie {
        Some(m) => m,
        None => return (None, None),
    };
    let cur_id = match state.current_resource_id.as_deref() {
        Some(s) => s,
        None => return (None, None),
    };
    // 优先用 state.active_season；再 fall back 到当前 resource 自带的 season；
    // 再 fall back 到「在 seasons[].resource_ids 里反查 cur_id 命中的那一季」
    // —— ResourceMeta.season 经常是 None（前端 r.season 字段缺失），单纯靠
    // resource.season 会回落到 seasons[0]，但用户其实在第 N 季，于是
    // entries 里找不到 cur_id，按钮就一直灰着。
    // 最后兜到 seasons[0]。
    let active = state
        .active_season
        .or_else(|| state.current_resource().and_then(|r| r.season))
        .or_else(|| {
            movie
                .seasons
                .iter()
                .find(|s| s.resource_ids.iter().any(|id| id == cur_id))
                .map(|s| s.season)
        })
        .or_else(|| movie.seasons.first().map(|s| s.season));

    // 收集"候选 id"。规则与右侧网格保持一致：
    //   - 多季：从 seasons[active] 拿 resource_ids，再用 movie.resources 反查
    //     补全；剩下可能存在 seasons 里没列的 resource（后端旧数据），不用。
    //   - 单季 / 电影：直接用 movie.resources。
    // 然后按"集数"升序排序——右侧网格是用 BTreeMap<EpKey, _> 排好的，如果这里
    // 用 resource_ids 数组的原始顺序，prev/next 在乱序后端下会跟UI看到的网格
    // 不一致（用户点"下一集"跳到几集之外）。EpKey 排序与 draw_resource_groups
    // 完全相同（数字>字母>movie），保证 prev/next 严格 = 网格的相邻方块。
    let mut entries: Vec<(EpKey, &crate::native_player::meta::ResourceMeta)> = if let Some(season) = active {
        movie
            .seasons
            .iter()
            .find(|s| s.season == season)
            .map(|s| {
                s.resource_ids
                    .iter()
                    .filter_map(|id| movie.resources.iter().find(|r| &r.id == id))
                    .map(|r| (resource_ep_key(r), r))
                    .collect()
            })
            .unwrap_or_default()
    } else {
        movie
            .resources
            .iter()
            .map(|r| (resource_ep_key(r), r))
            .collect()
    };
    if entries.is_empty() {
        return (None, None);
    }
    entries.sort_by(|a, b| a.0.cmp(&b.0));

    // 同一集可能有多个片源。按集移动，落到相邻集的第一个片源（与网格点击一致），
    // 否则「下一集」只会换到同一集的另一个片源。
    let cur_key = match entries.iter().find(|(_, r)| r.id == cur_id) {
        Some((key, _)) => key.clone(),
        None => return (None, None),
    };
    entries.dedup_by(|a, b| a.0 == b.0);
    let pos = match entries.iter().position(|(key, _)| *key == cur_key) {
        Some(p) => p,
        None => return (None, None),
    };
    let lookup = |idx: usize| -> Option<(String, String)> {
        let (_, r) = entries.get(idx)?;
        if r.url.is_empty() {
            None
        } else {
            Some((r.id.clone(), r.url.clone()))
        }
    };
    let prev = if pos > 0 { lookup(pos - 1) } else { None };
    let next = lookup(pos + 1);
    (prev, next)
}

/// Shared by episode navigation, grouping and selection.
fn resource_ep_key(r: &crate::native_player::meta::ResourceMeta) -> EpKey {
    match r.episode.as_deref() {
        None | Some("") => r.episode_title.clone().map(EpKey::Special).unwrap_or(EpKey::Movie),
        Some(s) => match s.parse::<i32>() {
            Ok(n) => EpKey::Number(n),
            Err(_) => EpKey::Label(s.to_string()),
        },
    }
}

/// 剧集至少有一个资源带集号或集名；电影和单文件内容都没有。
fn is_series(movie: &crate::native_player::meta::MovieMeta) -> bool {
    movie.resources.iter().any(|r| resource_ep_key(r) != EpKey::Movie)
}

/// 当前集（或电影）的全部片源，保留后端顺序。同集号但不同季的不算。
fn current_episode_sources(state: &PlayerState) -> Vec<&crate::native_player::meta::ResourceMeta> {
    let (Some(movie), Some(current)) = (state.movie.as_ref(), state.current_resource()) else {
        return Vec::new();
    };
    let season_of = |r: &crate::native_player::meta::ResourceMeta| {
        movie.seasons.iter().find(|s| s.resource_ids.contains(&r.id)).map(|s| s.season).or(r.season)
    };
    let key = resource_ep_key(current);
    let season = season_of(current);
    movie.resources.iter().filter(|r| resource_ep_key(r) == key && season_of(r) == season).collect()
}

/// 切到 `id` 时的起播位置（秒）。同一集换片源接着当前进度；换集从头。
/// 已经播到结尾也从头，否则新片源一加载就结束，会触发自动连播跳到下一集。
pub fn switch_start_position(state: &PlayerState, id: &str) -> f64 {
    let finished = state.duration > 0.0 && state.time_pos > state.duration - 5.0;
    if finished || !current_episode_sources(state).iter().any(|r| r.id == id) {
        return 0.0;
    }
    state.time_pos.max(0.0)
}

/// 圆形 / 类圆形图标按钮 —— 透明底 + hover 时浅青描边，参考 web Player
/// 的 ghost icon button。给上下集、静音、占位符号用。
fn draw_icon_button(
    ui: &mut egui::Ui,
    label: &str,
    tooltip: &str,
    enabled: bool,
    on_click: impl FnOnce(),
) {
    let cyan = Color32::from_rgb(0x22, 0xd3, 0xee);
    let text_color = if enabled {
        Color32::from_gray(235)
    } else {
        Color32::from_gray(95)
    };
    // 先 reserve 一个固定尺寸的 rect，用 painter 自己画——比 Frame+Label
    // 更可控（不带 inner padding 的微妙差异），看着也更整齐。
    let size = egui::vec2(34.0, 30.0);
    let (rect, resp) = ui.allocate_exact_size(
        size,
        if enabled {
            egui::Sense::click()
        } else {
            egui::Sense::hover()
        },
    );
    let resp = resp.on_hover_text(tooltip);
    let hovered = enabled && resp.hovered();
    let painter = ui.painter();
    if hovered {
        painter.rect_filled(
            rect,
            egui::CornerRadius::same(8),
            Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 30),
        );
        painter.rect_stroke(
            rect,
            egui::CornerRadius::same(8),
            egui::Stroke::new(1.0, cyan.gamma_multiply(0.7)),
            egui::StrokeKind::Inside,
        );
    }
    painter.text(
        rect.center(),
        egui::Align2::CENTER_CENTER,
        label,
        egui::FontId::proportional(14.0),
        if hovered { cyan } else { text_color },
    );
    if enabled && resp.clicked() {
        on_click();
    }
}

/// 横跨整宽的进度条，赛博风：双层凹槽 + 高亮 trail + 菱形把手 + 顶部辉光晕。
/// 自己用 Painter 画，不走 egui::Slider — Slider 默认外观太朴素而且滑块太小。
fn draw_progress_bar(
    ui: &mut egui::Ui,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    let max = state.duration.max(1.0);
    let cur = state.time_pos.clamp(0.0, max);
    let progress = (cur / max).clamp(0.0, 1.0) as f32;

    // 进度条占整行可用宽度，hit 区高 18px（含上下 padding 让鼠标好抓）。
    let avail_w = ui.available_width();
    let (rect, resp) = ui.allocate_exact_size(
        egui::vec2(avail_w, 18.0),
        egui::Sense::click_and_drag(),
    );
    let painter = ui.painter();

    // 真正的轨道居中 4px 高；hover 时长到 6px，赛博「抬升」感。
    let hover = resp.hovered() || resp.is_pointer_button_down_on();
    let track_h: f32 = if hover { 6.0 } else { 4.0 };
    let center_y = rect.center().y;
    let track_rect = egui::Rect::from_min_max(
        egui::pos2(rect.left(), center_y - track_h / 2.0),
        egui::pos2(rect.right(), center_y + track_h / 2.0),
    );

    // 背板：暗青色凹槽 + 微弱底光让它看着不是死黑。
    painter.rect_filled(
        track_rect,
        egui::CornerRadius::same((track_h / 2.0) as u8),
        Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 36),
    );

    // 已播放区段：青色实心 + 顶部一道更亮的高光线。
    let fill_right = rect.left() + avail_w * progress;
    let fill_rect = egui::Rect::from_min_max(
        egui::pos2(rect.left(), track_rect.top()),
        egui::pos2(fill_right, track_rect.bottom()),
    );
    painter.rect_filled(
        fill_rect,
        egui::CornerRadius::same((track_h / 2.0) as u8),
        cyan,
    );
    // 顶部 1px 高光 — 让 trail 像有体积。
    if fill_rect.width() > 2.0 {
        painter.rect_filled(
            egui::Rect::from_min_max(
                egui::pos2(fill_rect.left(), fill_rect.top()),
                egui::pos2(fill_rect.right(), fill_rect.top() + 1.0),
            ),
            egui::CornerRadius::ZERO,
            Color32::from_rgba_unmultiplied(255, 255, 255, 110),
        );
    }

    // 把手：菱形（赛博更搭，圆球太常规）。hover 时尺寸放大 + 加辉光圈。
    let knob_x = fill_right;
    let knob_size = if hover { 14.0_f32 } else { 11.0_f32 };
    // 菱形 = 4 个点的 convex_polygon
    let knob_pts = vec![
        egui::pos2(knob_x, center_y - knob_size / 2.0),
        egui::pos2(knob_x + knob_size / 2.0, center_y),
        egui::pos2(knob_x, center_y + knob_size / 2.0),
        egui::pos2(knob_x - knob_size / 2.0, center_y),
    ];
    if hover {
        // 辉光晕：两层半透明大菱形叠出 bloom。
        for (mul, alpha) in [(2.2_f32, 50_u8), (1.55_f32, 80_u8)] {
            let pts = vec![
                egui::pos2(knob_x, center_y - knob_size / 2.0 * mul),
                egui::pos2(knob_x + knob_size / 2.0 * mul, center_y),
                egui::pos2(knob_x, center_y + knob_size / 2.0 * mul),
                egui::pos2(knob_x - knob_size / 2.0 * mul, center_y),
            ];
            painter.add(egui::Shape::convex_polygon(
                pts,
                Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, alpha),
                egui::Stroke::NONE,
            ));
        }
    }
    painter.add(egui::Shape::convex_polygon(
        knob_pts,
        cyan,
        egui::Stroke::new(1.5, Color32::from_rgba_unmultiplied(255, 255, 255, 220)),
    ));

    // 鼠标拖动 → seek。点击 / 拖完都 commit；拖动过程中不发，避免 mpv 重定位刷屏。
    if resp.drag_stopped() || (resp.clicked() && !resp.is_pointer_button_down_on()) {
        if let Some(p) = resp.interact_pointer_pos() {
            let frac = ((p.x - rect.left()) / rect.width()).clamp(0.0, 1.0) as f64;
            actions.push(Action::Seek(frac * max));
        }
    }
}

/// 圆形 ghost 按钮：透明底，靠 1.5px 青色描边定型，hover/按下用颜色变化做反馈。
/// 给上下集 / 静音用。
fn draw_ghost_circle(
    ui: &mut egui::Ui,
    glyph: &str,
    tooltip: &str,
    enabled: bool,
    cyan: Color32,
    on_click: impl FnOnce(),
) {
    let circle_d = 34.0_f32;
    let row_h = 46.0_f32;
    let size = egui::vec2(circle_d, row_h);
    let (rect, resp) = ui.allocate_exact_size(
        size,
        if enabled {
            egui::Sense::click()
        } else {
            egui::Sense::hover()
        },
    );
    let resp = resp.on_hover_text(tooltip);
    let hovered = enabled && resp.hovered();
    let pressed = enabled && resp.is_pointer_button_down_on();
    let painter = ui.painter();
    let center = rect.center();
    let r = circle_d / 2.0 - 1.0;

    // 落地阴影：固定一层，offset 1。
    painter.circle_filled(
        egui::pos2(center.x, center.y + 1.0),
        r,
        Color32::from_rgba_unmultiplied(0, 0, 0, 60),
    );

    // 按下时按钮"陷下去"：填淡青底；hover 时填更淡的青；idle 透明。
    if pressed {
        painter.circle_filled(
            center,
            r,
            Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 80),
        );
    } else if hovered {
        painter.circle_filled(
            center,
            r,
            Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 30),
        );
    }

    let stroke_alpha: u8 = if !enabled { 60 } else if hovered || pressed { 230 } else { 130 };
    painter.circle_stroke(
        center,
        r,
        egui::Stroke::new(1.5, Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, stroke_alpha)),
    );

    let glyph_color = if !enabled {
        Color32::from_gray(85)
    } else if hovered || pressed {
        cyan
    } else {
        Color32::from_gray(220)
    };
    painter.text(
        center,
        egui::Align2::CENTER_CENTER,
        glyph,
        egui::FontId::proportional(13.0),
        glyph_color,
    );
    if enabled && resp.clicked() {
        on_click();
    }
}

/// 主按钮：纯色青色大圆 + 落地阴影 + 1px 顶部高光弧；点按时整体下沉 + 颜色变深。
/// 简单干净，没有手画渐变（避免条带感）。
fn draw_primary_circle(
    ui: &mut egui::Ui,
    glyph: &str,
    cyan: Color32,
    on_click: impl FnOnce(),
) {
    let size = egui::vec2(46.0, 46.0);
    let (rect, resp) = ui.allocate_exact_size(size, egui::Sense::click());
    let center = rect.center();
    let r = size.x.min(size.y) / 2.0 - 1.0;
    let painter = ui.painter();
    let hovered = resp.hovered();
    let pressed = resp.is_pointer_button_down_on();

    // ── 阴影 ──
    // 按下时阴影变小且更近（按钮"压"在底栏上的感觉）；idle 时离按钮远一点。
    let shadow_dy = if pressed { 1.0_f32 } else { 3.0 };
    let shadow_alpha: u8 = if pressed { 110 } else { 140 };
    painter.circle_filled(
        egui::pos2(center.x, center.y + shadow_dy),
        r,
        Color32::from_rgba_unmultiplied(0, 0, 0, shadow_alpha),
    );

    // ── 主体 ──
    // 三态纯色：press 较深，hover 略亮，idle 标准 cyan。
    // 按下时圆心同时下移 1px，强化下沉反馈。
    let (fill_color, body_dy) = if pressed {
        (lerp_color(cyan, Color32::BLACK, 0.18), 1.0)
    } else if hovered {
        (lerp_color(cyan, Color32::WHITE, 0.10), 0.0)
    } else {
        (cyan, 0.0)
    };
    let body_center = egui::pos2(center.x, center.y + body_dy);
    painter.circle_filled(body_center, r, fill_color);

    // ── 顶部高光弧 ──
    // 沿按钮顶部（210°~330°）画一段淡白弧，宽度 1.2px。pressed 时高光弱一档。
    paint_arc_stroke(
        painter,
        body_center,
        r - 2.5,
        std::f32::consts::PI * 1.17,
        std::f32::consts::PI * 1.83,
        1.2,
        Color32::from_rgba_unmultiplied(255, 255, 255, if pressed { 60 } else { 120 }),
    );

    // ── 边沿 ──
    // 1px 深色内描边切清边界，避免和底栏融在一起。
    painter.circle_stroke(
        body_center,
        r,
        egui::Stroke::new(1.0, Color32::from_rgba_unmultiplied(0, 0, 0, 70)),
    );

    painter.text(
        body_center,
        egui::Align2::CENTER_CENTER,
        glyph,
        egui::FontId::proportional(18.0),
        Color32::from_rgb(6, 12, 18),
    );

    if resp.clicked() {
        on_click();
    }
}

/// 圆弧描边（part of circle）：从 a0 到 a1，按 32 段折线绘制。a 是弧度，0=右、π/2=下（屏幕坐标）。
fn paint_arc_stroke(
    painter: &egui::Painter,
    center: egui::Pos2,
    r: f32,
    a0: f32,
    a1: f32,
    width: f32,
    color: Color32,
) {
    let segs = 32_i32;
    let step = (a1 - a0) / segs as f32;
    let mut prev = egui::pos2(center.x + r * a0.cos(), center.y + r * a0.sin());
    for i in 1..=segs {
        let a = a0 + step * (i as f32);
        let p = egui::pos2(center.x + r * a.cos(), center.y + r * a.sin());
        painter.line_segment([prev, p], egui::Stroke::new(width, color));
        prev = p;
    }
}

/// 用水平条纹近似矩形的垂直渐变。
fn paint_gradient_rect(
    painter: &egui::Painter,
    rect: egui::Rect,
    top: Color32,
    bot: Color32,
    corner: u8,
) {
    let steps = 14;
    let h = rect.height();
    for i in 0..steps {
        let t0 = i as f32 / steps as f32;
        let t1 = (i + 1) as f32 / steps as f32;
        let y0 = rect.top() + h * t0;
        let y1 = rect.top() + h * t1;
        let t = (t0 + t1) * 0.5;
        let min = egui::pos2(rect.left(), y0);
        let max = egui::pos2(rect.right(), y1);
        painter.rect_filled(
            egui::Rect::from_min_max(min, max),
            if i == 0 || i == steps - 1 {
                egui::CornerRadius::same(corner)
            } else {
                egui::CornerRadius::ZERO
            },
            lerp_color(top, bot, t),
        );
    }
}

/// 颜色按 t∈[0,1] 线性插值。
fn lerp_color(a: Color32, b: Color32, t: f32) -> Color32 {
    let t = t.clamp(0.0, 1.0);
    let lerp = |x: u8, y: u8| ((x as f32) * (1.0 - t) + (y as f32) * t).round() as u8;
    Color32::from_rgba_unmultiplied(
        lerp(a.r(), b.r()),
        lerp(a.g(), b.g()),
        lerp(a.b(), b.b()),
        lerp(a.a(), b.a()),
    )
}

/// 「芯片」按钮 — 矩形小标签，带垂直渐变和细描边，赛博 chip。
/// `active=true` 用青色实心填充（区别于普通态的透明 + 描边）。
fn draw_chip_button(
    ui: &mut egui::Ui,
    label: &str,
    cyan: Color32,
    active: bool,
    on_click: impl FnOnce(),
) -> egui::Response {
    // 自己 measure label 长度后 allocate；icon-only 时强制最小宽 36px 让它
    // 看着不像孤伶伶的小方块。font 走 14px——比纯文字稍大一点，PUA 图标
    // 在小字号下细节会糊。
    let font = egui::FontId::proportional(14.0);
    let galley = ui.fonts(|f| f.layout_no_wrap(label.into(), font.clone(), Color32::WHITE));
    let pad = egui::vec2(12.0, 7.0);
    let measured = galley.size() + egui::vec2(pad.x * 2.0, pad.y * 2.0);
    let size = egui::vec2(measured.x.max(36.0), measured.y.max(30.0));
    let (rect, resp) = ui.allocate_exact_size(size, egui::Sense::click());
    let hovered = resp.hovered();
    let painter = ui.painter();

    // 1) 落地阴影（active 时更明显）
    let shadow_alpha = if active { 100 } else { 50 };
    let shadow_rect = rect.translate(egui::vec2(0.0, 1.5));
    painter.rect_filled(
        shadow_rect.expand(0.5),
        egui::CornerRadius::same(4),
        Color32::from_rgba_unmultiplied(0, 0, 0, shadow_alpha),
    );

    // 2) 背景：active 用青色渐变填充；hover 用淡青；idle 透明（靠描边定型）
    let (top, bot, stroke_color, text_color, fill_idle) = if active {
        (
            lerp_color(cyan, Color32::WHITE, 0.30),
            lerp_color(cyan, Color32::BLACK, 0.20),
            cyan,
            Color32::from_rgb(6, 12, 18),
            false,
        )
    } else if hovered {
        (
            Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 55),
            Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 22),
            cyan,
            cyan,
            true,
        )
    } else {
        // idle：透明底，只靠双色描边给体积感
        (
            Color32::TRANSPARENT,
            Color32::TRANSPARENT,
            Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 110),
            Color32::from_gray(225),
            false,
        )
    };
    if active || fill_idle {
        paint_gradient_rect(painter, rect, top, bot, 4);
    }

    // 3) 顶部 1px 白高光（active 时）
    if active {
        painter.line_segment(
            [
                egui::pos2(rect.left() + 2.0, rect.top() + 1.0),
                egui::pos2(rect.right() - 2.0, rect.top() + 1.0),
            ],
            egui::Stroke::new(1.0, Color32::from_rgba_unmultiplied(255, 255, 255, 130)),
        );
    }

    // 4) 主描边 —— idle 时也走双色（顶亮底暗）让矩形也有体积感
    if active {
        painter.rect_stroke(
            rect,
            egui::CornerRadius::same(4),
            egui::Stroke::new(1.0, stroke_color),
            egui::StrokeKind::Inside,
        );
    } else {
        // 双色描边：顶部 + 底部分别更亮 / 更暗
        let top_a = if hovered { 230 } else { 160 };
        let bot_a = if hovered { 110 } else { 60 };
        paint_two_tone_rect_stroke(
            painter,
            rect,
            1.0,
            Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, top_a),
            Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, bot_a),
            4,
        );
    }

    painter.text(
        rect.center(),
        egui::Align2::CENTER_CENTER,
        label,
        font,
        text_color,
    );
    if resp.clicked() {
        on_click();
    }
    resp
}

/// 圆角矩形的双色描边：上边 + 左/右上半段 用 top 颜色；下边 + 左/右下半段 用 bot 颜色。
/// 角处用 line_segment 拼，不画严格圆角弧（视觉上 4px 的角看不出差别）。
fn paint_two_tone_rect_stroke(
    painter: &egui::Painter,
    rect: egui::Rect,
    width: f32,
    top: Color32,
    bot: Color32,
    _corner: u8,
) {
    let l = rect.left();
    let r = rect.right();
    let t = rect.top();
    let b = rect.bottom();
    let my = rect.center().y;
    // 顶边 + 左右上半段
    painter.line_segment([egui::pos2(l, t), egui::pos2(r, t)], egui::Stroke::new(width, top));
    painter.line_segment([egui::pos2(l, t), egui::pos2(l, my)], egui::Stroke::new(width, top));
    painter.line_segment([egui::pos2(r, t), egui::pos2(r, my)], egui::Stroke::new(width, top));
    // 底边 + 左右下半段
    painter.line_segment([egui::pos2(l, b), egui::pos2(r, b)], egui::Stroke::new(width, bot));
    painter.line_segment([egui::pos2(l, my), egui::pos2(l, b)], egui::Stroke::new(width, bot));
    painter.line_segment([egui::pos2(r, my), egui::pos2(r, b)], egui::Stroke::new(width, bot));
}

/// 在线字幕搜索 / 预览 / 绑定面板。
///
/// 视觉：居中浮窗，约 560×600，黑底青边，跟底栏整体调性一致。
/// 行为：
///   - 关键词输入框 + 搜索按钮，回车也触发
///   - 状态行：Loading / 候选数 / Error / busy 提示 / last_message
///   - 滚动列表：每行 = 标题 + 来源/语言/格式 chip + [预览] [绑定] 两个按钮
///   - ✕ 关闭按钮（or Esc 由主循环处理；这里只负责派 CloseSubtitleSearch）
fn draw_subtitle_search_window(
    ctx: &egui::Context,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
    search_buf: &mut String,
) {
    // 复制一份在线状态快照，避免在 UI 渲染期间长时间持锁。
    let snapshot: (
        SearchPhase,
        Option<String>,
        Option<String>,
    ) = match state.online_search_state.lock() {
        Ok(g) => {
            // SearchPhase 不是 Clone（Vec<OnlineCandidate> 自带 Clone），手工克隆。
            let phase = match &g.search {
                SearchPhase::Idle => SearchPhase::Idle,
                SearchPhase::Loading => SearchPhase::Loading,
                SearchPhase::Loaded(v) => SearchPhase::Loaded(v.clone()),
                SearchPhase::Error(s) => SearchPhase::Error(s.clone()),
            };
            (phase, g.busy_candidate.clone(), g.last_message.clone())
        }
        Err(_) => (SearchPhase::Idle, None, None),
    };
    let (phase, busy_candidate, last_message) = snapshot;

    let frame = egui::Frame {
        fill: Color32::from_rgba_unmultiplied(8, 12, 18, 245),
        stroke: egui::Stroke::new(1.0, cyan.gamma_multiply(0.55)),
        corner_radius: egui::CornerRadius::same(8),
        inner_margin: egui::Margin::same(16),
        outer_margin: egui::Margin::ZERO,
        shadow: egui::epaint::Shadow {
            offset: [0, 8],
            blur: 24,
            spread: 0,
            color: Color32::from_black_alpha(180),
        },
    };

    let mut should_close = false;

    // 计算可用高度：上下各留 60px 边距，避免顶部被 Win11 标题栏裁、
    // 底部被任务栏裁。max_height 由屏幕实际尺寸推导，不写死。
    let screen = ctx.screen_rect();
    let avail_h = (screen.height() - 120.0).max(360.0);
    let win_h = avail_h.min(640.0);

    egui::Window::new("在线字幕搜索")
        .frame(frame)
        .title_bar(false)        // 自己画标题行 → 关闭 egui 默认 chrome
        .collapsible(false)
        .resizable(true)
        .default_width(620.0)
        .default_height(win_h)
        .min_height(360.0)
        .max_height(avail_h)
        .anchor(egui::Align2::CENTER_CENTER, egui::vec2(0.0, 0.0))
        .show(ctx, |ui| {
            // 标题行 + ✕ 关闭。手画 close 让样式跟其他 chip 一致。
            ui.horizontal(|ui| {
                ui.label(
                    egui::RichText::new(format!("{} 在线字幕", icons::SUBTITLE))
                        .color(cyan)
                        .size(15.0)
                        .strong(),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    ui.scope(|ui| {
                        install_chip_style(ui, cyan);
                        if ui.button("✕").clicked() {
                            should_close = true;
                        }
                    });
                });
            });
            ui.add_space(6.0);
            ui.separator();
            ui.add_space(8.0);

            // 关键词输入 + 搜索按钮。回车 = 搜索。
            ui.horizontal(|ui| {
                ui.label(
                    egui::RichText::new("关键词")
                        .color(Color32::from_gray(180))
                        .size(12.0),
                );
                let resp = ui.add_sized(
                    egui::vec2(ui.available_width() - 96.0, 28.0),
                    egui::TextEdit::singleline(search_buf)
                        .hint_text("影片名 / 文件名"),
                );
                let triggered_enter = resp.lost_focus()
                    && ui.input(|i| i.key_pressed(egui::Key::Enter));
                ui.scope(|ui| {
                    install_chip_style(ui, cyan);
                    let btn = ui.button(
                        egui::RichText::new("搜索").color(Color32::from_gray(225)),
                    );
                    if btn.clicked() || triggered_enter {
                        if !search_buf.trim().is_empty() {
                            actions.push(Action::RunSubtitleSearch(
                                search_buf.trim().to_string(),
                            ));
                        }
                    }
                });
            });

            ui.add_space(8.0);

            // 状态行：phase + last_message
            match &phase {
                SearchPhase::Idle => {
                    ui.label(
                        egui::RichText::new("输入关键词后回车开始搜索。")
                            .color(Color32::from_gray(160))
                            .size(11.5),
                    );
                }
                SearchPhase::Loading => {
                    ui.label(
                        egui::RichText::new("正在搜索…")
                            .color(cyan)
                            .size(11.5),
                    );
                }
                SearchPhase::Loaded(items) => {
                    ui.label(
                        egui::RichText::new(format!("命中 {} 条候选", items.len()))
                            .color(Color32::from_gray(180))
                            .size(11.5),
                    );
                }
                SearchPhase::Error(msg) => {
                    ui.label(
                        egui::RichText::new(format!("错误：{msg}"))
                            .color(Color32::from_rgb(0xff, 0x6b, 0x6b))
                            .size(11.5),
                    );
                }
            }
            // 「正在预览」醒目横幅 ——————————————————————————
            // 用户反馈：之前用一行小字 "已预览：xxx（未绑定）" 不够明显。
            // 这里改成一张青色描边卡片：左侧大号 label 显示当前预览的
            // 字幕名（用 RichText.size(13) + strong），右侧直接挂「绑定
            // 保留」按钮。看到合适直接一键持久化，免得回搜索结果再点。
            // 真值来源：mpv 当前选中的 external sub track，反查 state.
            // preview_subtitles 拿到 candidate_id + label。
            let active_preview = state
                .tracks
                .iter()
                .find(|t| t.kind == "sub" && t.selected && t.external)
                .and_then(|t| t.external_filename.as_deref())
                .and_then(|path| {
                    state
                        .preview_subtitles
                        .iter()
                        .find(|sub| sub.tmp_path == path)
                });

            if let Some(prev) = active_preview {
                let banner_frame = egui::Frame {
                    fill: Color32::from_rgba_unmultiplied(
                        cyan.r(),
                        cyan.g(),
                        cyan.b(),
                        18,
                    ),
                    stroke: egui::Stroke::new(1.4, cyan),
                    corner_radius: egui::CornerRadius::same(8),
                    inner_margin: egui::Margin::symmetric(12, 10),
                    outer_margin: egui::Margin {
                        left: 0,
                        right: 0,
                        top: 0,
                        bottom: 4,
                    },
                    shadow: egui::epaint::Shadow::NONE,
                };
                banner_frame.show(ui, |ui| {
                    ui.horizontal(|ui| {
                        ui.with_layout(
                            egui::Layout::right_to_left(egui::Align::Center),
                            |ui| {
                                ui.scope(|ui| {
                                    install_chip_style(ui, cyan);
                                    let bind_btn = ui.button(
                                        egui::RichText::new("绑定保留")
                                            .color(Color32::from_gray(235))
                                            .size(12.0)
                                            .strong(),
                                    );
                                    if bind_btn.clicked() {
                                        actions.push(Action::BindOnlineSubtitle {
                                            candidate_id: prev.candidate_id.clone(),
                                            label: prev.label.clone(),
                                        });
                                    }
                                });
                                ui.add_space(8.0);
                                let remain = ui.available_width().max(160.0);
                                ui.allocate_ui_with_layout(
                                    egui::vec2(remain, 0.0),
                                    egui::Layout::top_down(egui::Align::LEFT),
                                    |ui| {
                                        ui.style_mut().wrap_mode =
                                            Some(egui::TextWrapMode::Wrap);
                                        ui.label(
                                            egui::RichText::new(format!(
                                                "{} 正在预览",
                                                icons::SUBTITLE
                                            ))
                                            .color(cyan)
                                            .size(11.0)
                                            .strong(),
                                        );
                                        ui.add_space(2.0);
                                        ui.label(
                                            egui::RichText::new(&prev.label)
                                                .color(Color32::from_gray(240))
                                                .size(13.0)
                                                .strong(),
                                        );
                                        ui.add_space(2.0);
                                        ui.label(
                                            egui::RichText::new(
                                                "临时挂载，未持久化 · 切集后丢失",
                                            )
                                            .color(Color32::from_gray(170))
                                            .size(10.5),
                                        );
                                    },
                                );
                            },
                        );
                    });
                });
            }

            // 状态行下面挂的瞬时反馈（下载中 / 绑定结果 / 错误等）。
            // 当横幅已经表达了「已预览：xxx」时，就压掉那条同义的 last_message
            // 避免重复信息；其它语义（下载中、绑定/删除反馈）仍然显示。
            if let Some(msg) = &last_message {
                let suppress = active_preview.is_some() && msg.starts_with("已预览：");
                if !suppress {
                    ui.label(
                        egui::RichText::new(msg)
                            .color(Color32::from_gray(170))
                            .italics()
                            .size(11.0),
                    );
                }
            }

            ui.add_space(8.0);

            // 候选列表
            if let SearchPhase::Loaded(items) = &phase {
                egui::ScrollArea::vertical()
                    .auto_shrink([false, true])
                    .show(ui, |ui| {
                        for item in items {
                            draw_candidate_row(ui, item, &busy_candidate, cyan, actions);
                        }
                    });
            }

            // 底部使用提示
            ui.add_space(6.0);
            ui.separator();
            ui.label(
                egui::RichText::new("「预览」会临时加载字幕、不持久化；觉得合适再点「绑定」。")
                    .color(Color32::from_gray(140))
                    .size(10.5),
            );
        });

    if should_close {
        actions.push(Action::CloseSubtitleSearch);
    }
}

fn draw_candidate_row(
    ui: &mut egui::Ui,
    item: &OnlineCandidate,
    busy_candidate: &Option<String>,
    cyan: Color32,
    actions: &mut Vec<Action>,
) {
    let busy = busy_candidate.as_deref() == Some(item.candidate_id.as_str());
    let frame = egui::Frame {
        fill: Color32::from_rgba_unmultiplied(255, 255, 255, 8),
        stroke: egui::Stroke::new(
            1.0,
            Color32::from_rgba_unmultiplied(255, 255, 255, 24),
        ),
        corner_radius: egui::CornerRadius::same(6),
        inner_margin: egui::Margin::same(10),
        outer_margin: egui::Margin {
            left: 0,
            right: 0,
            top: 0,
            bottom: 6,
        },
        shadow: egui::epaint::Shadow::NONE,
    };
    frame.show(ui, |ui| {
        // 右侧预览/绑定按钮先占位（right_to_left），剩余宽度给左侧标题 + chip 排。
        ui.horizontal(|ui| {
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                ui.scope(|ui| {
                    install_chip_style(ui, cyan);
                    let bind_btn = ui.add_enabled(
                        !busy,
                        egui::Button::new(
                            egui::RichText::new("绑定").color(Color32::from_gray(225)),
                        ),
                    );
                    if bind_btn.clicked() {
                        actions.push(Action::BindOnlineSubtitle {
                            candidate_id: item.candidate_id.clone(),
                            label: item.label.clone(),
                        });
                    }
                    ui.add_space(4.0);
                    let preview_btn = ui.add_enabled(
                        !busy,
                        egui::Button::new(
                            egui::RichText::new("预览").color(Color32::from_gray(225)),
                        ),
                    );
                    if preview_btn.clicked() {
                        actions.push(Action::PreviewOnlineSubtitle {
                            candidate_id: item.candidate_id.clone(),
                            label: item.label.clone(),
                        });
                    }
                    if busy {
                        ui.add_space(4.0);
                        ui.label(egui::RichText::new("处理中…").color(cyan).size(11.0));
                    }

                    ui.add_space(8.0);
                    let remain = ui.available_width().max(160.0);
                    ui.allocate_ui_with_layout(
                        egui::vec2(remain, 0.0),
                        egui::Layout::top_down(egui::Align::LEFT),
                        |ui| {
                            // 标题（强制 wrap，长 release 名不挤按钮）。
                            ui.style_mut().wrap_mode = Some(egui::TextWrapMode::Wrap);
                            ui.label(
                                egui::RichText::new(&item.label)
                                    .color(Color32::from_gray(232))
                                    .size(12.5)
                                    .strong(),
                            );
                            ui.add_space(5.0);
                            // 元信息 chip 排，仿网页版字幕管理：
                            //   来源站点(紫蓝) · 格式(灰) · 上传者(灰) · ↓下载数(灰)
                            //   · ⭐质量(灰) · 大小(灰)
                            let mut chips: Vec<(String, ChipTone)> = Vec::new();
                            if !item.source.is_empty() {
                                chips.push((item.source.clone(), ChipTone::Source));
                            }
                            if let Some(lang) = item.language.as_deref().filter(|s| !s.is_empty()) {
                                chips.push((lang.to_string(), ChipTone::Lang));
                            }
                            if let Some(fmt) = item.format.as_deref().filter(|s| !s.is_empty()) {
                                chips.push((fmt.to_uppercase(), ChipTone::Neutral));
                            }
                            if let Some(up) = item.uploader.as_deref().filter(|s| !s.is_empty()) {
                                chips.push((format!("👤 {up}"), ChipTone::Neutral));
                            }
                            if let Some(dl) =
                                item.download_number.as_deref().filter(|s| !s.is_empty())
                            {
                                chips.push((format!("↓ {dl}"), ChipTone::Neutral));
                            }
                            if let Some(q) = item.rating.as_deref().filter(|s| !s.is_empty()) {
                                chips.push((format!("⭐ {q}"), ChipTone::Neutral));
                            }
                            if let Some(sz) = item.file_size.as_deref().filter(|s| !s.is_empty()) {
                                chips.push((sz.to_string(), ChipTone::Neutral));
                            }
                            paint_chip_flow(ui, &chips);
                        },
                    );
                });
            });
        });
    });
}

/// 在当前 top_down ui 里画一排会自动换行的 meta chip（width 由 ui 可用宽决定）。
/// 用于候选行/字幕行的元信息展示。手动排版：累计 x，超宽换行。
fn paint_chip_flow(ui: &mut egui::Ui, chips: &[(String, ChipTone)]) {
    if chips.is_empty() {
        return;
    }
    let avail = ui.available_width().max(80.0);
    let chip_h = 17.0;
    let gap = 5.0;
    let line_gap = 4.0;
    let font = egui::FontId::proportional(10.5);
    // 预算总高度：先按宽度模拟换行，算需要几行。
    let ctx = ui.ctx().clone();
    let mut rows = 1usize;
    let mut x = 0.0_f32;
    let mut widths: Vec<f32> = Vec::with_capacity(chips.len());
    for (text, _) in chips {
        let tw = ctx
            .fonts(|f| f.layout_no_wrap(text.clone(), font.clone(), Color32::WHITE))
            .size()
            .x;
        let w = tw + 12.0;
        widths.push(w);
        if x + w > avail && x > 0.0 {
            rows += 1;
            x = 0.0;
        }
        x += w + gap;
    }
    let total_h = rows as f32 * chip_h + (rows.saturating_sub(1)) as f32 * line_gap;
    let (rect, _) = ui.allocate_exact_size(egui::vec2(avail, total_h), egui::Sense::hover());
    let painter = ui.painter();
    let mut cx = rect.left();
    let mut cy = rect.top() + chip_h / 2.0;
    for (i, (text, tone)) in chips.iter().enumerate() {
        let w = widths[i];
        if cx + w > rect.right() && cx > rect.left() {
            cx = rect.left();
            cy += chip_h + line_gap;
        }
        let (bg, fg) = chip_colors(*tone);
        let crect =
            egui::Rect::from_min_size(egui::pos2(cx, cy - chip_h / 2.0), egui::vec2(w, chip_h));
        painter.rect_filled(crect, egui::CornerRadius::same(3), bg);
        painter.text(
            egui::pos2(cx + 6.0, cy),
            egui::Align2::LEFT_CENTER,
            text,
            font.clone(),
            fg,
        );
        cx += w + gap;
    }
}

/// 字幕下拉：列表 = 「关闭字幕」 + 当前 resource 的 subtitles[] + mpv 内置的
/// sub track。点中后派发 SetSubtitle(Option<url>)。
/// mpv 一旦 sub-add 选中外挂，sid 会变；我们用 url 做唯一键比较干净。
fn draw_subtitle_menu(
    ui: &mut egui::Ui,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    let label = subtitle_button_label(state);
    let close_panel = |ui: &mut egui::Ui| {
        ui.ctx()
            .data_mut(|d| d.insert_temp(egui::Id::new("pc_subtitle_panel_open"), false));
    };
    cyber_popup_panel(ui, cyan, "pc_subtitle_panel_open", &label, 380.0, |ui| {
        // 「当前正在播放哪条字幕」靠 mpv 的 selected 字段反查（见旧实现注释）：
        // external 轨用 external_filename 匹配 url/tmp_path；内嵌轨用 track.id。
        let active_sub_track = state
            .tracks
            .iter()
            .find(|t| t.kind == "sub" && t.selected);
        let active_external_path = active_sub_track
            .filter(|t| t.external)
            .and_then(|t| t.external_filename.as_deref());
        let active_internal_id = active_sub_track.filter(|t| !t.external).map(|t| t.id);
        let off_active = matches!(state.current_sid.as_deref(), Some("no"))
            || active_sub_track.is_none();

        // 「关闭字幕」常驻顶部（不进 ScrollArea 内的分段，但这里整体已在
        // popup 的 ScrollArea 里，直接画即可）。
        if cyber_list_row(ui, "关闭字幕", off_active, cyan).clicked() {
            actions.push(Action::SetSubtitle(None));
            close_panel(ui);
        }
        ui.add_space(4.0);

        // 段 1：在线 · 已绑定 ————————————————————————
        let bound: Vec<_> = state
            .current_resource()
            .map(|r| r.subtitles.iter().collect::<Vec<_>>())
            .unwrap_or_default();
        if !bound.is_empty() {
            cyber_section_title(ui, "已绑定", "BOUND", cyan);
            for sub in bound {
                let display = sub
                    .display_name
                    .clone()
                    .or_else(|| sub.label.clone())
                    .or_else(|| sub.format.clone())
                    .unwrap_or_else(|| sub.id.clone());
                let active = active_external_path.map(|p| p == sub.url).unwrap_or(false);
                let pending = state.pending_delete_sid.as_deref() == Some(sub.id.as_str());
                ui.push_id(&sub.id, |ui| {
                    if pending {
                        // 二次确认：整行红框 + 「确定 / 取消」，沿用旧 helper。
                        let (row, confirm, cancel) =
                            menu_row_confirm_delete(ui, &display, cyan);
                        if confirm.clicked() {
                            actions.push(Action::ConfirmDeleteSubtitle(sub.id.clone()));
                        } else if cancel.clicked() || row.clicked() {
                            actions.push(Action::CancelDeleteSubtitle);
                        }
                    } else {
                        let chips = sub_meta_chips(
                            sub.source.as_deref(),
                            sub.provider_name.as_deref(),
                            sub.language.as_deref(),
                            sub.format.as_deref(),
                            sub.web_player_supported,
                        );
                        let (row, del) = cyber_sub_row(
                            ui,
                            &display,
                            &chips,
                            active,
                            cyan,
                            Some((icons::DELETE, true)),
                        );
                        let row = row.on_hover_text(&display);
                        if del.map(|d| d.clicked()).unwrap_or(false) {
                            actions.push(Action::RequestDeleteSubtitle(sub.id.clone()));
                        } else if row.clicked() {
                            actions.push(Action::SetSubtitle(Some(sub.url.clone())));
                            close_panel(ui);
                        }
                    }
                });
                ui.add_space(4.0);
            }
        }

        // 段 2：内嵌 ——————————————————————————————
        let internal: Vec<_> = state
            .tracks
            .iter()
            .filter(|t| t.kind == "sub" && !t.external)
            .collect();
        if !internal.is_empty() {
            cyber_section_title(ui, "内嵌字幕", "EMBEDDED", cyan);
            for t in internal {
                let display = t
                    .title
                    .clone()
                    .or_else(|| t.lang.clone())
                    .unwrap_or_else(|| format!("内嵌 #{}", t.id));
                let active = active_internal_id == Some(t.id);
                // 内嵌字幕 chip：语言 + codec（codec 可判断是否图形字幕）。
                let chips = sub_meta_chips(
                    Some("embedded"),
                    None,
                    t.lang.as_deref(),
                    t.codec.as_deref(),
                    None,
                );
                let resp = ui
                    .push_id(t.id, |ui| {
                        let (row, _) =
                            cyber_sub_row(ui, &display, &chips, active, cyan, None);
                        row.on_hover_text(&display)
                    })
                    .inner;
                if resp.clicked() {
                    actions.push(Action::SetSubtitleTrack(t.id));
                    close_panel(ui);
                }
                ui.add_space(4.0);
            }
        }

        // 段 3：在线 · 临时预览 —————————————————————
        if !state.preview_subtitles.is_empty() {
            cyber_section_title(ui, "临时预览", "PREVIEW", cyan);
            for prev in &state.preview_subtitles {
                let active = active_external_path
                    .map(|p| p == prev.tmp_path)
                    .unwrap_or(false);
                let chips: Vec<(String, ChipTone)> = vec![("预览".to_string(), ChipTone::Neutral)];
                // 正在播的预览条目右侧挂「绑定」按钮，方便持久化。
                let action = if active { Some(("绑定", false)) } else { None };
                let (row, btn) = ui
                    .push_id(&prev.candidate_id, |ui| {
                        cyber_sub_row(ui, &prev.label, &chips, active, cyan, action)
                    })
                    .inner;
                let row = row.on_hover_text(&prev.label);
                if btn.map(|b| b.clicked()).unwrap_or(false) {
                    actions.push(Action::BindOnlineSubtitle {
                        candidate_id: prev.candidate_id.clone(),
                        label: prev.label.clone(),
                    });
                    close_panel(ui);
                } else if row.clicked() {
                    actions.push(Action::SetSubtitle(Some(prev.tmp_path.clone())));
                    close_panel(ui);
                }
                ui.add_space(4.0);
            }
        }

        // 段 4：在线 · 搜索结果（点击预览）—————————————
        let candidates: Vec<crate::native_player::controller::OnlineCandidate> = state
            .online_search_state
            .lock()
            .ok()
            .and_then(|g| match &g.search {
                crate::native_player::controller::SearchPhase::Loaded(items) => {
                    Some(items.clone())
                }
                _ => None,
            })
            .unwrap_or_default();
        let busy_cid: Option<String> = state
            .online_search_state
            .lock()
            .ok()
            .and_then(|g| g.busy_candidate.clone());
        let unpreviewed: Vec<_> = candidates
            .iter()
            .filter(|c| {
                !state
                    .preview_subtitles
                    .iter()
                    .any(|p| p.candidate_id == c.candidate_id)
            })
            .collect();
        if !unpreviewed.is_empty() {
            cyber_section_title(ui, "搜索结果", "SEARCH · 点击预览", cyan);
            for c in unpreviewed {
                let busy = busy_cid.as_deref() == Some(c.candidate_id.as_str());
                let title = if busy {
                    format!("⏳ {}", c.label)
                } else {
                    c.label.clone()
                };
                // 搜索候选 chip：来源/语言/格式 + 下载数/上传者/大小。
                let mut chips = sub_meta_chips(
                    Some("online_bound"),
                    Some(c.source.as_str()).filter(|s| !s.is_empty()),
                    c.language.as_deref(),
                    c.format.as_deref(),
                    None,
                );
                if let Some(dl) = c.download_number.as_deref().filter(|s| !s.is_empty()) {
                    chips.push((format!("↓{dl}"), ChipTone::Neutral));
                }
                if let Some(up) = c.uploader.as_deref().filter(|s| !s.is_empty()) {
                    chips.push((up.to_string(), ChipTone::Neutral));
                }
                if let Some(sz) = c.file_size.as_deref().filter(|s| !s.is_empty()) {
                    chips.push((sz.to_string(), ChipTone::Neutral));
                }
                let (row, _) = ui
                    .push_id(&c.candidate_id, |ui| {
                        cyber_sub_row(ui, &title, &chips, false, cyan, None)
                    })
                    .inner;
                if row.on_hover_text(&c.label).clicked() && !busy {
                    actions.push(Action::PreviewOnlineSubtitle {
                        candidate_id: c.candidate_id.clone(),
                        label: c.label.clone(),
                    });
                    // 不关面板：用户多半要继续在列表里换字幕看哪条合适。
                }
                ui.add_space(4.0);
            }
        }

        // 搜索在线字幕入口 —— 最底部。
        cyber_section_title(ui, "在线字幕", "ONLINE", cyan);
        if cyber_list_row(
            ui,
            &format!("{} 搜索在线字幕…", icons::SUBTITLE),
            false,
            cyan,
        )
        .clicked()
        {
            actions.push(Action::OpenSubtitleSearch);
            close_panel(ui);
        }
    });
}

/// 字幕菜单的小节标题：青色弱化文字，配上下分隔线把不同来源段视觉切开。
/// 用 ui.label + manual separator 而不是 ui.collapsing/heading —— 我们不想要
/// 折叠箭头或大字号，纯粹是个分组提示。
fn section_header(ui: &mut egui::Ui, text: &str, cyan: Color32) {
    ui.add_space(2.0);
    ui.separator();
    ui.add_space(2.0);
    // header 文字用 cyan 70% 亮度 + 11px size + 字间距让它看起来像 chapter title
    // 而不是可点击行；前面留 12px 内边距对齐 menu_row 的 text_pos。
    let avail_w = ui.available_width();
    let (rect, _) = ui.allocate_exact_size(
        egui::vec2(avail_w, 18.0),
        egui::Sense::hover(),
    );
    let painter = ui.painter();
    let dim_cyan = Color32::from_rgba_unmultiplied(
        cyan.r(),
        cyan.g(),
        cyan.b(),
        180,
    );
    painter.text(
        egui::pos2(rect.left() + 12.0, rect.center().y),
        egui::Align2::LEFT_CENTER,
        text,
        egui::FontId::proportional(11.5),
        dim_cyan,
    );
    ui.add_space(2.0);
}

fn subtitle_button_label(state: &PlayerState) -> String {
    // 只显示「图标 + (N)」+ 下拉箭头；选中具体字幕也不挂文字 — 文字会让按钮
    // 一下变得很长很丑，用户从 hover tooltip 或下拉里看明细就够。
    // 计数 (N) 留下来，因为这是用户判断"字幕有没有对接到"的唯一信号；
    // 三段来源（已绑定 / 内嵌 / 临时预览）都算进去，跟下拉里的总条数对得上。
    let bound_count = state
        .current_resource()
        .map(|r| r.subtitles.len())
        .unwrap_or(0);
    let int_count = state
        .tracks
        .iter()
        .filter(|t| t.kind == "sub" && !t.external)
        .count();
    let preview_count = state.preview_subtitles.len();
    let total = bound_count + int_count + preview_count;
    if total > 0 {
        format!("{} ({total})", icons::SUBTITLE)
    } else {
        format!("{}", icons::SUBTITLE)
    }
}

/// 音轨下拉：从 mpv track-list 拉 audio 类。aid="no" 当作禁音，几乎不会出现。
/// 与设置面板同款自管 Area 弹层（脱离 menu bar hover 联动）+ 赛博列表行视觉。
fn draw_audio_menu(
    ui: &mut egui::Ui,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    let label = audio_button_label(state);
    cyber_popup_panel(ui, cyan, "pc_audio_panel_open", &label, 360.0, |ui| {
        cyber_section_title(ui, "音轨", "AUDIO", cyan);
        let audios: Vec<_> = state.audio_tracks().collect();
        if audios.is_empty() {
            ui.colored_label(Color32::from_gray(140), "（无音轨信息）");
            return;
        }
        for t in audios {
            // 蓝光 mkv 的轨道 title 大多是 release 全名（每条音轨都一样的
            // "Transformers.Age.of.Extinction.2014.2160p.BluRay..."），完全没区分度。
            // PotPlayer 也是优先 lang+codec+声道+采样率+码率 来描述音轨。
            // 这里同样把"语言+技术细节"作主显示位，title 降级到 tooltip。
            let lang_label = t
                .lang
                .as_deref()
                .map(|s| s.to_string())
                .filter(|s| !s.is_empty() && s != "und");
            let tech = format_audio_tech(t);
            let row_label = match (lang_label, tech.is_empty()) {
                (Some(lang), false) => format!("#{} · {} · {}", t.id, lang, tech),
                (Some(lang), true) => format!("#{} · {}", t.id, lang),
                (None, false) => format!("#{} · {}", t.id, tech),
                (None, true) => {
                    // 啥都没有，退到 title / "音轨 #N"。
                    let primary = t
                        .title
                        .clone()
                        .or_else(|| t.codec.clone())
                        .unwrap_or_else(|| format!("音轨 #{}", t.id));
                    format!("#{} · {}", t.id, primary)
                }
            };
            // tooltip 给 release 全称（如果有 title），让用户在需要时看完整名。
            let hover_text = match &t.title {
                Some(title) if !title.is_empty() => format!("{}\n{}", row_label, title),
                _ => row_label.clone(),
            };
            let resp = cyber_list_row(ui, &row_label, t.selected, cyan).on_hover_text(&hover_text);
            if resp.clicked() {
                actions.push(Action::SetAudioTrack(t.id));
                // 选完即关面板（与旧 ui.close() 行为一致）。
                ui.ctx()
                    .data_mut(|d| d.insert_temp(egui::Id::new("pc_audio_panel_open"), false));
            }
            ui.add_space(4.0);
        }
    });
}

const SOURCE_PANEL: &str = "pc_source_panel_open";

/// 片源菜单：剧集当前集有多个片源时才出现，与音轨菜单同款弹层。
fn draw_source_menu(
    ui: &mut egui::Ui,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    // 电影的片源列在右侧面板，这里不重复。
    let sources = match &state.movie {
        Some(movie) if is_series(movie) => current_episode_sources(state),
        _ => Vec::new(),
    };
    if sources.len() < 2 {
        // 按钮不画时清掉展开标志，否则 popup_open 会一直为真。
        ui.ctx().data_mut(|d| d.insert_temp(egui::Id::new(SOURCE_PANEL), false));
        return;
    }
    ui.add_space(6.0);
    let label = format!("{} ({})", icons::SOURCES, sources.len());
    cyber_popup_panel(ui, cyan, SOURCE_PANEL, &label, 380.0, |ui| {
        cyber_section_title(ui, "片源", "SOURCE", cyan);
        let before = actions.len();
        for source in sources {
            let active = state.current_resource_id.as_deref() == Some(source.id.as_str());
            draw_source_row(ui, source, active, actions, cyan);
            ui.add_space(6.0);
        }
        if actions.len() != before {
            ui.ctx().data_mut(|d| d.insert_temp(egui::Id::new(SOURCE_PANEL), false));
        }
    });
}

/// 按 PotPlayer 的格式拼音轨技术细节："TrueHD · 7.1 · 48.0 kHz · 1.51 Mbps"。
/// 缺哪个跳过哪个；全缺时返回空串，调用方据此降级。
fn format_audio_tech(t: &crate::native_player::controller::TrackInfo) -> String {
    let mut parts: Vec<String> = Vec::new();
    if let Some(c) = &t.codec {
        parts.push(c.to_uppercase());
    }
    if let Some(ch) = t.audio_channels {
        parts.push(match ch {
            1 => "Mono".into(),
            2 => "Stereo".into(),
            6 => "5.1".into(),
            8 => "7.1".into(),
            n => format!("{n} Ch"),
        });
    }
    if let Some(sr) = t.samplerate {
        // 48000 → "48.0 kHz"，44100 → "44.1 kHz"
        let khz = sr as f64 / 1000.0;
        parts.push(format!("{khz:.1} kHz"));
    }
    if let Some(br) = t.bitrate {
        // mpv demux-bitrate 是 bps；>=1Mbps 用 Mbps，否则 kbps
        let bps = br as f64;
        if bps >= 1_000_000.0 {
            parts.push(format!("{:.2} Mbps", bps / 1_000_000.0));
        } else if bps > 0.0 {
            parts.push(format!("{} kbps", (bps / 1000.0).round() as i64));
        }
    }
    parts.join(" · ")
}

fn audio_button_label(_state: &PlayerState) -> String {
    // 同 subtitle —— 只留图标 + 箭头。具体在哪条轨上从下拉菜单里看，按钮
    // 上不挂文本（"音轨·en" 这种短码看着像 chip 上贴胶布）。
    format!("{}", icons::AUDIO)
}

/// 倍速文本：保留必要小数位，去掉尾随的 0 —— `1.0` → `1`，`1.25` → `1.25`，`1.5` → `1.5`。
fn format_speed(s: f64) -> String {
    let mut t = format!("{:.2}", s);
    if t.contains('.') {
        while t.ends_with('0') {
            t.pop();
        }
        if t.ends_with('.') {
            t.pop();
        }
    }
    t
}

/// -1 / +1 are incremental clicks; 0 is an explicit reset. Values remain mpv-owned.
fn settings_stepper(
    ui: &mut egui::Ui,
    label: &str,
    value: &str,
    can_decrease: bool,
    can_increase: bool,
    reset: bool,
    buttons: (&str, &str),
    cyan: Color32,
) -> Option<i8> {
    let mut change = None;
    ui.horizontal(|ui| {
        ui.add_sized([64.0, 30.0], egui::Label::new(egui::RichText::new(label).color(Color32::from_gray(200))));
        if ui.add_enabled_ui(can_decrease, |ui| cyber_card_sized(ui, buttons.0, false, cyan, 32.0)).inner.clicked() {
            change = Some(-1);
        }
        let (rect, _) = ui.allocate_exact_size(egui::vec2(58.0, 30.0), egui::Sense::hover());
        ui.painter().rect_filled(rect, egui::CornerRadius::same(5), Color32::from_rgba_unmultiplied(34, 211, 238, 22));
        ui.painter().text(rect.center(), egui::Align2::CENTER_CENTER, value, egui::FontId::monospace(12.0), cyan);
        if ui.add_enabled_ui(can_increase, |ui| cyber_card_sized(ui, buttons.1, false, cyan, 32.0)).inner.clicked() {
            change = Some(1);
        }
        if reset && cyber_card_sized(ui, "重置", false, cyan, 44.0).clicked() {
            change = Some(0);
        }
    });
    change
}

fn subtitle_color_swatch(ui: &mut egui::Ui, label: &str, color: Color32, active: bool, cyan: Color32) -> egui::Response {
    let (rect, response) = ui.allocate_exact_size(egui::vec2(61.0, 32.0), egui::Sense::click());
    let enabled = ui.is_enabled();
    let fill = if enabled { color } else { color.gamma_multiply(0.25) };
    if active {
        ui.painter().rect_filled(rect.expand(3.0), egui::CornerRadius::same(7), cyan.gamma_multiply(0.35));
    }
    ui.painter().rect_filled(rect, egui::CornerRadius::same(4), fill);
    ui.painter().rect_stroke(rect, egui::CornerRadius::same(4), egui::Stroke::new(if active { 2.0 } else { 1.0 },
        if active || response.hovered() { cyan } else { Color32::from_gray(90) }), egui::StrokeKind::Inside);
    ui.painter().text(rect.center(), egui::Align2::CENTER_CENTER,
        if active { format!("✓ {label}") } else { label.to_string() },
        egui::FontId::proportional(13.0), if enabled { Color32::from_rgb(8, 18, 22) } else { Color32::from_gray(120) });
    response.on_hover_text(format!("字幕颜色：{label}"))
}

fn subtitle_background_enabled(color: &str) -> bool {
    let color = color.trim_start_matches('#');
    match color.len() {
        8 => u8::from_str_radix(&color[..2], 16).is_ok_and(|alpha| alpha > 0),
        6 => true,
        _ => false,
    }
}

/// 字幕样式分区 —— 按当前选中字幕轨的 codec 智能 gating：
///   - 图形字幕（PGS/VOBSUB 等）：样式 property 完全无效 → 灰显提示，不画控件。
///   - ASS/SSA：自带样式，sub-color/sub-font-size 默认不生效，需开「强制覆盖」开关。
///   - 文本字幕（srt/webvtt/mov_text 等）：字号/位置/颜色直接生效。
fn draw_sub_style_section(
    ui: &mut egui::Ui,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    // 从 track-list 找当前选中的字幕轨 codec。selected=true 且 kind=="sub"。
    let codec = state
        .tracks
        .iter()
        .find(|t| t.kind == "sub" && t.selected)
        .and_then(|t| t.codec.as_deref())
        .map(|c| c.to_ascii_lowercase());

    // 图形字幕：样式不可调，提示后直接返回。
    let is_bitmap = matches!(
        codec.as_deref(),
        Some(
            "hdmv_pgs_subtitle"
                | "dvd_subtitle"
                | "dvb_subtitle"
                | "dvb_teletext"
                | "xsub"
                | "arib_caption"
        )
    );
    if is_bitmap {
        ui.colored_label(
            Color32::from_gray(140),
            "内嵌图形字幕（PGS/VOBSUB），不可更改样式",
        );
        return;
    }

    let is_ass = matches!(codec.as_deref(), Some("ass") | Some("ssa"));
    if is_ass {
        ui.colored_label(
            Color32::from_gray(170),
            "ASS/SSA 字幕：需开启「强制覆盖」样式才生效",
        );
        ui.push_id("forceass", |ui| {
            let mut on = state.force_ass_override;
            if ui.checkbox(&mut on, "强制覆盖 ASS 样式").changed() {
                actions.push(Action::SetForceAssOverride(on));
            }
        });
    }

    if state.current_sid.as_deref() == Some("no") {
        ui.colored_label(Color32::from_gray(140), "未开启字幕");
        return;
    }

    // Text controls preserve the earlier button-based interaction; ASS requires override.
    let enabled = !is_ass || state.force_ass_override;
    ui.add_enabled_ui(enabled, |ui| {
        ui.push_id("subsize", |ui| {
            if let Some(step) = settings_stepper(ui, "字号", &format!("{:.1}×", state.sub_scale),
                state.sub_scale > 0.3, state.sub_scale < 3.0, true, ("A−", "A+"), cyan) {
                let value = if step == 0 { 1.0 } else { ((state.sub_scale * 10.0).round() + f64::from(step)) / 10.0 };
                actions.push(Action::SetSubScale(value.clamp(0.3, 3.0)));
            }
        });
        ui.push_id("subpos", |ui| {
            if let Some(step) = settings_stepper(ui, "位置", &state.sub_pos.to_string(),
                state.sub_pos > 0, state.sub_pos < 150, false, ("↑", "↓"), cyan) {
                actions.push(Action::SetSubPos((state.sub_pos + i64::from(step) * 5).clamp(0, 150)));
            }
        });
        ui.push_id("subcolor", |ui| {
            ui.label("颜色");
            ui.horizontal_wrapped(|ui| {
                for (lbl, hex, color) in [
                    ("白", "#FFFFFF", Color32::WHITE),
                    ("黄", "#FFFF00", Color32::YELLOW),
                    ("绿", "#00FF00", Color32::GREEN),
                    ("青", "#22D3EE", Color32::from_rgb(34, 211, 238)),
                ] {
                    let active = state.sub_color.eq_ignore_ascii_case(hex);
                    if subtitle_color_swatch(ui, lbl, color, active, cyan).clicked() {
                        actions.push(Action::SetSubColor(hex.to_string()));
                    }
                }
            });
        });
        ui.add_space(6.0);
        ui.push_id("subborder", |ui| {
            if let Some(step) = settings_stepper(ui, "描边", &format!("{:.2}", state.sub_border_size),
                state.sub_border_size > 0.0, state.sub_border_size < 10.0, false, ("−", "+"), cyan) {
                actions.push(Action::SetSubBorderSize((state.sub_border_size + f64::from(step) * 0.5).clamp(0.0, 10.0)));
            }
        });
        ui.push_id("subbackground", |ui| {
            let on = state.sub_border_style == "background-box" && subtitle_background_enabled(&state.sub_back_color);
            ui.horizontal(|ui| {
                ui.add_sized([64.0, 30.0], egui::Label::new("背景"));
                if cyber_card(ui, "关", !on, cyan).clicked() {
                    actions.push(Action::SetSubBorderStyle("outline-and-shadow".into()));
                    actions.push(Action::SetSubBackColor("#00000000".into()));
                }
                if cyber_card(ui, "开", on, cyan).clicked() {
                    actions.push(Action::SetSubBackColor("#80000000".into()));
                    actions.push(Action::SetSubBorderStyle("background-box".into()));
                }
            });
        });
    });
}

/// 设置齿轮面板 —— 把倍速 + 同步/字幕样式/画面/工具整合进一个下拉。
/// 仿 draw_speed_menu 的 menu_button 外壳，内部 ScrollArea + section_header 分区。
/// 设置面板分区标题 —— 仿网页版：暗青小字 + 拉宽字距 + `· ENGLISH` 后缀，
/// 看着像 chapter label 而不是可点行。左边一道 2px 青色竖条做装饰。
fn cyber_section_title(ui: &mut egui::Ui, zh: &str, en: &str, cyan: Color32) {
    ui.add_space(10.0);
    let avail_w = ui.available_width();
    let (rect, _) = ui.allocate_exact_size(egui::vec2(avail_w, 16.0), egui::Sense::hover());
    let painter = ui.painter();
    // 左侧装饰竖条
    painter.rect_filled(
        egui::Rect::from_min_size(
            egui::pos2(rect.left(), rect.center().y - 6.0),
            egui::vec2(2.5, 12.0),
        ),
        egui::CornerRadius::same(1),
        cyan,
    );
    let dim_cyan = Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 200);
    // 中文标题
    let zh_galley = painter.layout_no_wrap(
        zh.to_string(),
        egui::FontId::proportional(11.5),
        dim_cyan,
    );
    let zh_w = zh_galley.size().x;
    painter.galley(
        egui::pos2(rect.left() + 10.0, rect.center().y - zh_galley.size().y / 2.0),
        zh_galley,
        dim_cyan,
    );
    // 英文后缀（更暗、更小、字距感）
    let faint = Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 90);
    painter.text(
        egui::pos2(rect.left() + 10.0 + zh_w + 8.0, rect.center().y),
        egui::Align2::LEFT_CENTER,
        format!("· {en}"),
        egui::FontId::monospace(9.5),
        faint,
    );
    ui.add_space(8.0);
}

/// 设置面板里的网格卡片按钮 —— 仿网页版的实心 chip：选中态青边发光填充，
/// 未选深底白细边，hover 青边。等宽（由 ui 的 horizontal_wrapped 自动换行）。
fn cyber_card(ui: &mut egui::Ui, label: &str, active: bool, cyan: Color32) -> egui::Response {
    cyber_card_sized(ui, label, active, cyan, 54.0)
}

fn cyber_card_sized(
    ui: &mut egui::Ui,
    label: &str,
    active: bool,
    cyan: Color32,
    min_w: f32,
) -> egui::Response {
    let font = egui::FontId::proportional(12.5);
    let galley = ui.fonts(|f| f.layout_no_wrap(label.into(), font.clone(), Color32::WHITE));
    let w = (galley.size().x + 18.0).max(min_w);
    let (rect, resp) = ui.allocate_exact_size(egui::vec2(w, 30.0), egui::Sense::click());
    let enabled = ui.is_enabled();
    let hovered = resp.hovered() && enabled;
    let painter = ui.painter();
    let r4 = egui::CornerRadius::same(5);

    let (fill, stroke_c, text_c) = if !enabled {
        (
            Color32::from_rgba_unmultiplied(0, 0, 0, 80),
            Color32::from_rgba_unmultiplied(255, 255, 255, 18),
            Color32::from_gray(110),
        )
    } else if active {
        // 选中：青色半透明填充 + 实青边 + 外发光
        painter.rect_filled(
            rect.expand(1.5),
            egui::CornerRadius::same(7),
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 28),
        );
        (
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 48),
            cyan,
            cyan,
        )
    } else if hovered {
        (
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 22),
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 150),
            cyan,
        )
    } else {
        (
            Color32::from_rgba_unmultiplied(0, 0, 0, 100),
            Color32::from_rgba_unmultiplied(255, 255, 255, 28),
            Color32::from_gray(215),
        )
    };
    painter.rect_filled(rect, r4, fill);
    painter.rect_stroke(rect, r4, egui::Stroke::new(1.0, stroke_c), egui::StrokeKind::Inside);
    painter.text(
        rect.center(),
        egui::Align2::CENTER_CENTER,
        label,
        font,
        text_c,
    );
    resp
}

/// 全宽列表行卡片 —— 用于音轨/字幕这种「带长文本描述」的可选行。选中态青边
/// 发光填充 + 左侧青竖条；hover 青边；未选深底白细边。返回 Response。
fn cyber_list_row(ui: &mut egui::Ui, label: &str, active: bool, cyan: Color32) -> egui::Response {
    let avail_w = ui.available_width();
    let font = egui::FontId::proportional(13.0);
    let (rect, resp) = ui.allocate_exact_size(egui::vec2(avail_w, 32.0), egui::Sense::click());
    let hovered = resp.hovered();
    let painter = ui.painter();
    let r5 = egui::CornerRadius::same(5);

    let (fill, stroke_c, text_c) = if active {
        painter.rect_filled(
            rect.expand(1.0),
            egui::CornerRadius::same(6),
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 24),
        );
        (
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 42),
            cyan,
            cyan,
        )
    } else if hovered {
        (
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 20),
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 140),
            cyan,
        )
    } else {
        (
            Color32::from_rgba_unmultiplied(0, 0, 0, 90),
            Color32::from_rgba_unmultiplied(255, 255, 255, 22),
            Color32::from_gray(218),
        )
    };
    painter.rect_filled(rect, r5, fill);
    painter.rect_stroke(rect, r5, egui::Stroke::new(1.0, stroke_c), egui::StrokeKind::Inside);
    // 选中行左侧 2.5px 青竖条
    if active {
        painter.rect_filled(
            egui::Rect::from_min_size(
                egui::pos2(rect.left() + 3.0, rect.center().y - 8.0),
                egui::vec2(2.5, 16.0),
            ),
            egui::CornerRadius::same(1),
            cyan,
        );
    }
    painter.text(
        egui::pos2(rect.left() + 12.0, rect.center().y),
        egui::Align2::LEFT_CENTER,
        label,
        font,
        text_c,
    );
    resp
}

/// 一枚元信息小标签的配色意图。仿网页版字幕管理的 chip 配色：来源站点用品牌色、
/// 不兼容用红、语言用青、其余中性。
#[derive(Clone, Copy)]
enum ChipTone {
    /// 来源站点（SubHD / SrtKu 等）—— 紫蓝品牌色。
    Source,
    /// 语言 —— 青色。
    Lang,
    /// 中性（格式 / 大小 / 上传者 / 下载数）—— 灰。
    Neutral,
    /// 警示（web 不兼容）—— 红。
    Warn,
}

fn chip_colors(tone: ChipTone) -> (Color32, Color32) {
    // 返回 (背景, 文字)。背景半透明，文字高亮同色系。
    match tone {
        ChipTone::Source => (
            Color32::from_rgba_unmultiplied(0x81, 0x8c, 0xf8, 40),
            Color32::from_rgb(0xb4, 0xbb, 0xfb),
        ),
        ChipTone::Lang => (
            Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 38),
            Color32::from_rgb(0x67, 0xe8, 0xf9),
        ),
        ChipTone::Warn => (
            Color32::from_rgba_unmultiplied(0xef, 0x44, 0x44, 45),
            Color32::from_rgb(0xfc, 0xa5, 0xa5),
        ),
        ChipTone::Neutral => (
            Color32::from_rgba_unmultiplied(255, 255, 255, 20),
            Color32::from_gray(190),
        ),
    }
}

/// 在给定起点画一枚 meta chip，返回画完后的右边缘 x（供下一枚续画）。
/// y 为 chip 行的垂直中心。超出 max_right 时不画（截断），返回原 x。
fn paint_meta_chip(
    painter: &egui::Painter,
    fonts: &egui::Context,
    x: f32,
    cy: f32,
    text: &str,
    tone: ChipTone,
    max_right: f32,
) -> f32 {
    let font = egui::FontId::proportional(10.5);
    let galley = fonts.fonts(|f| f.layout_no_wrap(text.to_string(), font.clone(), Color32::WHITE));
    let tw = galley.size().x;
    let pad_x = 6.0;
    let chip_w = tw + pad_x * 2.0;
    let chip_h = 16.0;
    if x + chip_w > max_right {
        return x; // 放不下就不画，避免溢出行宽
    }
    let (bg, fg) = chip_colors(tone);
    let rect = egui::Rect::from_min_size(egui::pos2(x, cy - chip_h / 2.0), egui::vec2(chip_w, chip_h));
    painter.rect_filled(rect, egui::CornerRadius::same(3), bg);
    painter.text(
        egui::pos2(x + pad_x, cy),
        egui::Align2::LEFT_CENTER,
        text,
        font,
        fg,
    );
    x + chip_w + 5.0
}

/// 字幕行卡片 —— 仿详情页字幕管理：第一行主标题，第二行一排元信息 chip
/// （来源/语言/格式/大小/上传者/下载数/不兼容警示）。可选右侧动作按钮
/// （删除 ✕ / 绑定）。返回 (整行 Response, 可选动作按钮 Response)。
///   - `title`：主标题（display_name / release 名）。
///   - `chips`：元信息列表 (文本, 色调)，按序左→右排，放不下自动截断。
///   - `active`：是否当前播放（左竖条 + 青边发光）。
///   - `action`：Some((按钮文本, 是否危险红)) 时右侧画按钮。
fn cyber_sub_row(
    ui: &mut egui::Ui,
    title: &str,
    chips: &[(String, ChipTone)],
    active: bool,
    cyan: Color32,
    action: Option<(&str, bool)>,
) -> (egui::Response, Option<egui::Response>) {
    let avail_w = ui.available_width();
    let row_h = 54.0; // 两行：标题 + chip 排，留呼吸空间不挤
    let (rect, row_resp) = ui.allocate_exact_size(egui::vec2(avail_w, row_h), egui::Sense::click());
    let hovered = row_resp.hovered();

    // 右侧动作按钮区（先占位，决定文字可用宽度）。
    let btn_w = 34.0_f32;
    let has_action = action.is_some();
    let content_right = if has_action {
        rect.right() - btn_w - 10.0
    } else {
        rect.right() - 10.0
    };

    let (fill, stroke_c, title_c) = if active {
        ui.painter().rect_filled(
            rect.expand(1.0),
            egui::CornerRadius::same(7),
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 22),
        );
        (
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 40),
            cyan,
            cyan,
        )
    } else if hovered {
        (
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 18),
            Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 130),
            Color32::from_gray(235),
        )
    } else {
        (
            Color32::from_rgba_unmultiplied(0, 0, 0, 95),
            Color32::from_rgba_unmultiplied(255, 255, 255, 22),
            Color32::from_gray(220),
        )
    };
    let r6 = egui::CornerRadius::same(6);
    ui.painter().rect_filled(rect, r6, fill);
    ui.painter()
        .rect_stroke(rect, r6, egui::Stroke::new(1.0, stroke_c), egui::StrokeKind::Inside);
    if active {
        ui.painter().rect_filled(
            egui::Rect::from_min_size(
                egui::pos2(rect.left() + 3.0, rect.center().y - 12.0),
                egui::vec2(2.5, 24.0),
            ),
            egui::CornerRadius::same(1),
            cyan,
        );
    }

    let left = rect.left() + 12.0;
    // 主标题：单行截断（省略号），绝不换行——换行会顶到下一行造成文字重叠。
    let title_font = egui::FontId::proportional(13.0);
    let title_top = rect.top() + 12.0;
    {
        let max_w = (content_right - left).max(20.0);
        let mut job = egui::text::LayoutJob::single_section(
            title.to_string(),
            egui::text::TextFormat {
                font_id: title_font.clone(),
                color: title_c,
                ..Default::default()
            },
        );
        job.wrap = egui::text::TextWrapping {
            max_width: max_w,
            max_rows: 1,
            ..Default::default()
        };
        let galley = ui.fonts(|f| f.layout_job(job));
        ui.painter().galley(egui::pos2(left, title_top), galley, title_c);
    }
    // 第二行 chip 排
    let chip_cy = rect.bottom() - 15.0;
    let mut x = left;
    let ctx = ui.ctx().clone();
    let painter = ui.painter();
    for (text, tone) in chips {
        if text.is_empty() {
            continue;
        }
        x = paint_meta_chip(painter, &ctx, x, chip_cy, text, *tone, content_right);
    }

    // 右侧动作按钮
    let action_resp = if let Some((btn_label, danger)) = action {
        let brect = egui::Rect::from_min_size(
            egui::pos2(rect.right() - btn_w - 6.0, rect.center().y - 13.0),
            egui::vec2(btn_w, 26.0),
        );
        let bresp = ui.interact(brect, row_resp.id.with("act"), egui::Sense::click());
        let bhover = bresp.hovered();
        let (bbg, bfg) = if danger {
            if bhover {
                (Color32::from_rgba_unmultiplied(0xef, 0x44, 0x44, 60), Color32::from_rgb(0xfc, 0xa5, 0xa5))
            } else {
                (Color32::from_rgba_unmultiplied(0xef, 0x44, 0x44, 22), Color32::from_rgb(0xf8, 0x71, 0x71))
            }
        } else if bhover {
            (Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 55), cyan)
        } else {
            (Color32::from_rgba_unmultiplied(cyan.r(), cyan.g(), cyan.b(), 26), cyan)
        };
        let p = ui.painter();
        p.rect_filled(brect, egui::CornerRadius::same(5), bbg);
        p.rect_stroke(
            brect,
            egui::CornerRadius::same(5),
            egui::Stroke::new(1.0, bfg),
            egui::StrokeKind::Inside,
        );
        p.text(
            brect.center(),
            egui::Align2::CENTER_CENTER,
            btn_label,
            egui::FontId::proportional(12.0),
            bfg,
        );
        Some(bresp)
    } else {
        None
    };

    (row_resp, action_resp)
}

/// 把一条字幕的元信息拼成 chip 列表（来源/语言/格式/大小/不兼容）。
fn sub_meta_chips(
    source: Option<&str>,
    provider_name: Option<&str>,
    language: Option<&str>,
    format: Option<&str>,
    web_supported: Option<bool>,
) -> Vec<(String, ChipTone)> {
    let mut chips: Vec<(String, ChipTone)> = Vec::new();
    // 来源：优先在线站点名；否则按 source 给中文。
    let src_label = provider_name
        .map(|p| p.to_string())
        .or_else(|| match source {
            // sidecar = 视频同目录的外挂字幕文件；embedded = 容器里的轨道。
            Some("sidecar") => Some("外挂".to_string()),
            Some("embedded") => Some("内嵌".to_string()),
            Some("manual_upload") => Some("上传".to_string()),
            Some("online_bound") => Some("在线".to_string()),
            _ => None,
        });
    if let Some(s) = src_label {
        chips.push((s, ChipTone::Source));
    }
    if let Some(l) = language.filter(|s| !s.is_empty()) {
        chips.push((l.to_string(), ChipTone::Lang));
    }
    if let Some(f) = format.filter(|s| !s.is_empty()) {
        chips.push((f.to_uppercase(), ChipTone::Neutral));
    }
    if web_supported == Some(false) {
        chips.push(("网页不兼容".to_string(), ChipTone::Warn));
    }
    chips
}
/// 各自复制 menu_button（menu bar 的 sibling hover 联动是这批面板要根治的毛病）
/// 与 Area 定位 / 限高 / 点击外部关闭逻辑。
///   - `id_key`：本面板的唯一标识（open 标志 + Area 都用它派生）。
///   - `trigger_label`：chip 上的文本（图标）。
///   - `panel_w`：面板宽度。
///   - `body`：在已铺好赛博 Frame + 限高 ScrollArea 的 ui 里画内容。
fn cyber_popup_panel(
    ui: &mut egui::Ui,
    cyan: Color32,
    id_key: &'static str,
    trigger_label: &str,
    panel_w: f32,
    body: impl FnOnce(&mut egui::Ui),
) {
    let open_id = egui::Id::new(id_key);
    let mut open = ui.ctx().data(|d| d.get_temp::<bool>(open_id).unwrap_or(false));

    let trigger = draw_chip_button(ui, trigger_label, cyan, open, || {
        open = !open;
    });
    let trigger_rect = trigger.rect;
    ui.ctx().data_mut(|d| d.insert_temp(open_id, open));

    if !open {
        return;
    }

    let screen = ui.ctx().screen_rect();
    let right = trigger_rect.right();
    let bottom_anchor = trigger_rect.top() - 10.0;
    let max_h = (bottom_anchor - screen.top() - 16.0).clamp(160.0, 560.0);

    let area_resp = egui::Area::new(open_id.with("area"))
        .order(egui::Order::Foreground)
        .default_size(egui::vec2(panel_w, max_h))
        .fixed_pos(egui::pos2(right, bottom_anchor))
        .pivot(egui::Align2::RIGHT_BOTTOM)
        .show(ui.ctx(), |ui| {
            egui::Frame {
                fill: Color32::from_rgba_unmultiplied(10, 12, 18, 248),
                stroke: egui::Stroke::new(1.2, cyan),
                corner_radius: egui::CornerRadius::same(10),
                inner_margin: egui::Margin::symmetric(14, 12),
                shadow: egui::epaint::Shadow {
                    offset: [0, 0],
                    blur: 28,
                    spread: 2,
                    color: Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 60),
                },
                ..Default::default()
            }
            .show(ui, |ui| {
                ui.set_width(panel_w - 28.0);
                ui.set_min_height(max_h - 24.0);
                egui::ScrollArea::vertical()
                    .max_height(max_h - 24.0)
                    .min_scrolled_height(max_h - 24.0)
                    .auto_shrink([false, false])
                    .show(ui, |ui| {
                        body(ui);
                    });
            });
        });

    if ui.ctx().input(|i| i.pointer.any_click()) {
        let clicked_in = area_resp.response.hovered()
            || ui
                .ctx()
                .input(|i| i.pointer.interact_pos())
                .map(|p| area_resp.response.rect.contains(p) || trigger_rect.contains(p))
                .unwrap_or(false);
        if !clicked_in {
            ui.ctx().data_mut(|d| d.insert_temp(open_id, false));
        }
    }
}

/// 设置齿轮面板。**不用 menu_button**——egui 的 menu bar 会让同排的字幕/音轨
/// 按钮在面板打开时一 hover 就自动切换展开（sibling 联动）。改成：齿轮 chip
/// 点击切换一个持久 open 标志（存 egui memory），open 时用独立 Area 把面板浮在
/// 按钮上方，自己控位置 + 限高（不超出屏幕）+ 点击面板外关闭。彻底脱离联动。
fn draw_settings_menu(
    ui: &mut egui::Ui,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    cyber_popup_panel(ui, cyan, "pc_settings_panel_open", icons::SETTINGS, 320.0, |ui| {
        settings_panel_body(ui, state, actions, cyan);
    });
}

/// 设置面板正文：增量按钮、真彩色块，连续调节时保持面板展开。
fn settings_panel_body(
    ui: &mut egui::Ui,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    let label_color = Color32::from_gray(180);

    // ===== 播放 · PLAYBACK =====
    cyber_section_title(ui, "播放", "PLAYBACK", cyan);
    ui.push_id("speed", |ui| {
        ui.colored_label(label_color, "倍速");
        ui.horizontal_wrapped(|ui| {
            for s in [0.5, 1.0, 1.25, 1.5, 2.0] {
                let active = (state.speed - s).abs() < 0.01;
                if cyber_card(ui, &format!("{}x", format_speed(s)), active, cyan).clicked() {
                    actions.push(Action::SetSpeed(s));
                }
            }
        });
    });
    ui.add_space(6.0);
    ui.push_id("sleep", |ui| {
        ui.colored_label(label_color, "睡眠定时器");
        let on = state.sleep_deadline.is_some();
        ui.horizontal_wrapped(|ui| {
            for m in [15u64, 30, 60, 90] {
                if cyber_card(ui, &format!("{m}分"), false, cyan).clicked() {
                    actions.push(Action::SetSleepTimer {
                        minutes: m,
                        kind: state.sleep_kind,
                    });
                }
            }
            if cyber_card(ui, "关闭", !on, cyan).clicked() {
                actions.push(Action::CancelSleepTimer);
            }
        });
    });
    ui.add_space(6.0);
    ui.push_id("abloop", |ui| {
        ui.colored_label(label_color, "A-B 复读");
        ui.horizontal_wrapped(|ui| {
            if cyber_card(ui, "设 A 点", state.ab_loop_a.is_some(), cyan).clicked() {
                actions.push(Action::SetAbLoopA);
            }
            if cyber_card(ui, "设 B 点", state.ab_loop_b.is_some(), cyan).clicked() {
                actions.push(Action::SetAbLoopB);
            }
            if cyber_card(ui, "清除", false, cyan).clicked() {
                actions.push(Action::ClearAbLoop);
            }
        });
    });

    // ===== 同步 · SYNC =====
    cyber_section_title(ui, "同步", "SYNC", cyan);
    ui.push_id("subdelay", |ui| {
        ui.colored_label(label_color, format!("字幕偏移   {:+.1}s", state.sub_delay));
        ui.horizontal_wrapped(|ui| {
            for (label, delta) in [("−1.0s", -1.0), ("−0.5s", -0.5), ("+0.5s", 0.5), ("+1.0s", 1.0)] {
                if cyber_card_sized(ui, label, false, cyan, 62.0).clicked() {
                    actions.push(Action::SetSubDelay(((state.sub_delay + delta) * 10.0).round() / 10.0));
                }
            }
        });
    });
    ui.add_space(4.0);
    ui.push_id("audelay", |ui| {
        ui.colored_label(label_color, format!("音频偏移   {:+.1}s", state.audio_delay));
        ui.horizontal_wrapped(|ui| {
            for (label, delta) in [("−1.0s", -1.0), ("−0.5s", -0.5), ("+0.5s", 0.5), ("+1.0s", 1.0)] {
                if cyber_card_sized(ui, label, false, cyan, 62.0).clicked() {
                    actions.push(Action::SetAudioDelay(((state.audio_delay + delta) * 10.0).round() / 10.0));
                }
            }
        });
    });

    // ===== 字幕样式 · SUBTITLE =====
    cyber_section_title(ui, "字幕样式", "SUBTITLE", cyan);
    draw_sub_style_section(ui, state, actions, cyan);

    // ===== 画面 · VIDEO =====
    cyber_section_title(ui, "画面", "VIDEO", cyan);
    for (key, lbl, val, mk) in [
        ("bright", "亮度", state.brightness, 0u8),
        ("contrast", "对比度", state.contrast, 1),
        ("saturation", "饱和度", state.saturation, 2),
        ("gamma", "Gamma", state.gamma, 3),
    ] {
        ui.push_id(key, |ui| {
            if let Some(step) = settings_stepper(ui, lbl, &val.to_string(), val > -100, val < 100, false, ("−", "+"), cyan) {
                let v = (val + i64::from(step) * 5).clamp(-100, 100);
                actions.push(match mk {
                    0 => Action::SetBrightness(v),
                    1 => Action::SetContrast(v),
                    2 => Action::SetSaturation(v),
                    _ => Action::SetGamma(v),
                });
            }
        });
        ui.add_space(2.0);
    }
    if cyber_card_sized(ui, "全部重置", false, cyan, 92.0).clicked() {
        actions.extend([Action::SetBrightness(0), Action::SetContrast(0), Action::SetSaturation(0), Action::SetGamma(0)]);
    }
    ui.push_id("aspect", |ui| {
        ui.colored_label(label_color, "画面比例");
        let cur = state.current_aspect.as_deref();
        ui.horizontal_wrapped(|ui| {
            for (lbl, val) in [
                ("原始", "-1"),
                ("16:9", "16:9"),
                ("4:3", "4:3"),
                ("1.85", "1.85"),
                ("2.35", "2.35"),
            ] {
                let active = match val {
                    "-1" => cur.is_none(),
                    _ => cur == Some(val),
                };
                if cyber_card(ui, lbl, active, cyan).clicked() {
                    actions.push(Action::SetAspect(val.to_string()));
                }
            }
        });
    });

    // ===== 工具 · TOOLS =====
    cyber_section_title(ui, "工具", "TOOLS", cyan);
    ui.push_id("tools", |ui| {
        ui.horizontal_wrapped(|ui| {
            if cyber_card_sized(ui, "截图", false, cyan, 72.0).clicked() {
                actions.push(Action::Screenshot);
            }
        });
    });
    ui.add_space(4.0);
}

/// 倍速下拉：固定 5 档（0.5/1.0/1.25/1.5/2.0），选中时加 ✓ 标记。
#[allow(dead_code)]
fn draw_speed_menu(
    ui: &mut egui::Ui,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    use egui::menu;
    let label = format!("{}x", format_speed(state.speed.max(0.01)));
    ui.scope(|ui| {
        install_chip_style(ui, cyan);
        let _ = menu::menu_button(ui, pill_text(&label, cyan, false), |ui| {
        ui.set_min_width(140.0);
        for s in [0.5, 1.0, 1.25, 1.5, 2.0] {
            let active = (state.speed - s).abs() < 0.01;
            let row_label = format!("{}x", format_speed(s));
            if menu_row(ui, &row_label, active, cyan).clicked() {
                actions.push(Action::SetSpeed(s));
                ui.close();
            }
        }
        });
    });
}

/// 清晰度菜单 —— 仅云转码资源画。第一次打开时派发 LoadQualities 获取当前资源的
/// 档位，失败可在菜单内重试。仿 draw_speed_menu：触发按钮显示
/// 当前档位 label，下拉列出当前 resource 的所有 qualities 档位，点中派发
/// SwitchQuality(url)（主循环保留进度切档）。当前档靠 state.current_quality_url
/// 反查匹配；缺失时退到 default 档 / 首档。
fn draw_resolution_menu(
    ui: &mut egui::Ui,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    use egui::menu;
    // 先把档位 + 原文件 URL 从 state 里 clone 出来，释放对 state 的借用，闭包里
    // 才能 push action（与 draw_subtitle_menu 1585 行的 collect 模式一致）。
    let (resource_id, qualities, original_url) = match state.current_resource() {
        Some(r) if r.cloud_transcode => (r.id.clone(), r.qualities.clone(), r.url.clone()),
        _ => return,
    };
    let load = state.quality_loads.get(&resource_id);
    let cur_url = state.current_quality_url.clone();
    let quality_label = |q: &crate::native_player::meta::QualityMeta| -> String {
        q.label
            .as_deref()
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .unwrap_or_else(|| q.resolution.to_uppercase())
    };
    // 当前在播：cur_url=None → 原文件（首帧默认，画质最高）；否则匹配某转码档。
    // 找不到匹配（理论不会）也按原画处理，避免误高亮。
    let on_original = cur_url.is_none();
    let active_q_idx = cur_url
        .as_deref()
        .and_then(|u| qualities.iter().position(|q| q.url == u));
    // 触发按钮标签：原画 / 当前转码档 label。
    let button_label = if on_original {
        "原画".to_string()
    } else {
        active_q_idx
            .and_then(|i| qualities.get(i))
            .map(quality_label)
            .unwrap_or_else(|| "原画".to_string())
    };
    ui.scope(|ui| {
        install_chip_style(ui, cyan);
        let _ = menu::menu_button(ui, pill_text(&button_label, cyan, false), |ui| {
            ui.set_min_width(160.0);
            // 「原画」行置顶：原始文件直链，画质最高、不经转码。点它切回原文件。
            if menu_row(ui, "原画（原始文件）", on_original, cyan).clicked() {
                if !on_original {
                    actions.push(Action::SwitchQuality { url: original_url.clone() });
                }
                ui.close();
            }
            if qualities.is_empty() {
                match load {
                    // 菜单第一次打开：此时才请求。主循环按资源去重，重复派发无副作用。
                    None => actions.push(Action::LoadQualities { resource_id: resource_id.clone() }),
                    Some(load) => {
                        if let Some(message) = load.failure() {
                            if menu_row(ui, &format!("{message}，点击重试"), false, cyan).clicked() {
                                actions.push(Action::LoadQualities { resource_id: resource_id.clone() });
                            }
                        }
                    }
                }
                if load.map_or(true, |l| l.is_loading()) {
                    ui.label(egui::RichText::new("正在获取清晰度…").color(Color32::from_gray(140)).size(12.0));
                }
            }
            for (i, q) in qualities.iter().enumerate() {
                let active = !on_original && active_q_idx == Some(i);
                let row_label = quality_label(q);
                if menu_row(ui, &row_label, active, cyan).clicked() {
                    if !active {
                        actions.push(Action::SwitchQuality { url: q.url.clone() });
                    }
                    ui.close();
                }
            }
        });
    });
}

/// 下拉行：通用样式 — 选中时左侧加青色 ✓，hover 灰底。返回 Response 给调用方
/// 判断 click。
/// 下拉行：通用样式 — 选中时左侧加青色 ✓，hover 浅青底+青字。返回 Response 给调用方
/// 判断 click。手画 hover 而不是用 egui::Button(frame=true) —— Button 的默认描边
/// 在下拉里会把每行画成独立按钮，看着碎；我们要 web list-item 那种整行高亮。
fn menu_row(
    ui: &mut egui::Ui,
    label: &str,
    active: bool,
    cyan: Color32,
) -> egui::Response {
    let (resp, _) = menu_row_inner(ui, label, active, cyan, None);
    resp
}

/// 带行内按钮的版本：右侧画一个 chip 风格小按钮，行点击 = 主操作（如预览），
/// 按钮点击 = 副操作（如绑定）。返回 (row_resp, Some(button_resp))。
/// 调用方先判断 button.clicked，再判断 row.clicked，避免命中按钮区域时
/// 行同时触发双动作。
fn menu_row_with_button(
    ui: &mut egui::Ui,
    label: &str,
    active: bool,
    cyan: Color32,
    button_label: &str,
) -> (egui::Response, egui::Response) {
    let (row, btn) = menu_row_inner_styled(
        ui,
        label,
        active,
        cyan,
        Some(button_label),
        false,
    );
    (row, btn.expect("right button requested"))
}

/// 跟 `menu_row_with_button` 同款，但按钮渲染成「危险」配色（透明底 + 红 hover），
/// 用于已绑定字幕行右侧的删除 ✕。
fn menu_row_with_danger_button(
    ui: &mut egui::Ui,
    label: &str,
    active: bool,
    cyan: Color32,
    button_label: &str,
) -> (egui::Response, egui::Response) {
    let (row, btn) = menu_row_inner_styled(
        ui,
        label,
        active,
        cyan,
        Some(button_label),
        true,
    );
    (row, btn.expect("right button requested"))
}

/// menu_row 的实际渲染实现 —— button_label 为 None 时不画按钮、第二个返回值为 None。
fn menu_row_inner(
    ui: &mut egui::Ui,
    label: &str,
    active: bool,
    cyan: Color32,
    button_label: Option<&str>,
) -> (egui::Response, Option<egui::Response>) {
    menu_row_inner_styled(ui, label, active, cyan, button_label, false)
}

/// 二次确认行 —— 行内挂两个按钮：「确定」(红警示色) + 「取消」(灰)。整行点击
/// 视为取消。返回 (row, confirm, cancel)。
fn menu_row_confirm_delete(
    ui: &mut egui::Ui,
    label: &str,
    cyan: Color32,
) -> (egui::Response, egui::Response, egui::Response) {
    let avail_w = ui.available_width();
    let row_h = 28.0_f32;
    let (rect, row_resp) = ui.allocate_exact_size(
        egui::vec2(avail_w, row_h),
        egui::Sense::click(),
    );
    let painter = ui.painter().clone();
    // 整行用警示色淡底，让二次确认态在视觉上跟普通行明显区分。
    painter.rect_filled(
        rect,
        egui::CornerRadius::same(3),
        Color32::from_rgba_unmultiplied(0xef, 0x44, 0x44, 22),
    );

    // 两个按钮从右往左排：取消(48) → 确定(48)，间距 6。
    let btn_w = 48.0;
    let btn_h = 20.0;
    let cancel_rect = egui::Rect::from_min_size(
        egui::pos2(
            rect.right() - btn_w - 8.0,
            rect.center().y - btn_h / 2.0,
        ),
        egui::vec2(btn_w, btn_h),
    );
    let confirm_rect = egui::Rect::from_min_size(
        egui::pos2(
            cancel_rect.left() - btn_w - 6.0,
            rect.center().y - btn_h / 2.0,
        ),
        egui::vec2(btn_w, btn_h),
    );

    let confirm_id = ui.id().with(label).with("__confirm_btn");
    let cancel_id = ui.id().with(label).with("__cancel_btn");
    let confirm_resp = ui.interact(confirm_rect, confirm_id, egui::Sense::click());
    let cancel_resp = ui.interact(cancel_rect, cancel_id, egui::Sense::click());

    // 确定 = 实心红
    let red = Color32::from_rgb(0xef, 0x44, 0x44);
    let confirm_bg = if confirm_resp.hovered() {
        red
    } else {
        Color32::from_rgba_unmultiplied(0xef, 0x44, 0x44, 100)
    };
    let confirm_fg = if confirm_resp.hovered() {
        Color32::WHITE
    } else {
        Color32::from_rgba_unmultiplied(0xff, 0xe0, 0xe0, 255)
    };
    painter.rect_filled(confirm_rect, egui::CornerRadius::same(3), confirm_bg);
    painter.text(
        confirm_rect.center(),
        egui::Align2::CENTER_CENTER,
        "确定",
        egui::FontId::proportional(11.0),
        confirm_fg,
    );

    // 取消 = ghost (青描边)
    let cancel_bg = if cancel_resp.hovered() {
        Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 60)
    } else {
        Color32::TRANSPARENT
    };
    let cancel_fg = if cancel_resp.hovered() {
        cyan
    } else {
        Color32::from_gray(220)
    };
    painter.rect_filled(cancel_rect, egui::CornerRadius::same(3), cancel_bg);
    painter.rect_stroke(
        cancel_rect,
        egui::CornerRadius::same(3),
        egui::Stroke::new(
            1.0,
            Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 110),
        ),
        egui::StrokeKind::Outside,
    );
    painter.text(
        cancel_rect.center(),
        egui::Align2::CENTER_CENTER,
        "取消",
        egui::FontId::proportional(11.0),
        cancel_fg,
    );

    // 左侧 label —— 截断省略号，跟 menu_row_inner 一致。
    let label_left = rect.left() + 12.0;
    let max_text_width = (confirm_rect.left() - label_left - 8.0).max(40.0);
    let mut job = egui::text::LayoutJob::single_section(
        format!("删除「{label}」?"),
        egui::TextFormat {
            font_id: egui::FontId::proportional(12.5),
            color: Color32::from_rgb(0xff, 0xc8, 0xc8),
            ..Default::default()
        },
    );
    job.wrap.max_width = max_text_width;
    job.wrap.max_rows = 1;
    job.wrap.break_anywhere = true;
    let galley = ui.fonts(|f| f.layout_job(job));
    let text_y = rect.center().y - galley.size().y / 2.0;
    painter.galley(
        egui::pos2(label_left, text_y),
        galley,
        Color32::from_rgb(0xff, 0xc8, 0xc8),
    );

    (row_resp, confirm_resp, cancel_resp)
}

fn menu_row_inner_styled(
    ui: &mut egui::Ui,
    label: &str,
    active: bool,
    cyan: Color32,
    button_label: Option<&str>,
    button_danger: bool,
) -> (egui::Response, Option<egui::Response>) {
    // 整行 allocate：宽 = 当前 ui 可用宽，避免 hover 高亮宽窄不一。行高 26
    // 给按钮（20px）留 3px 上下间距，太矮会让 hover 高亮看着憋。
    let avail_w = ui.available_width();
    let row_h = if button_label.is_some() { 28.0 } else { 24.0 };
    let (rect, resp) = ui.allocate_exact_size(
        egui::vec2(avail_w, row_h),
        egui::Sense::click(),
    );
    let hovered = resp.hovered();

    let bg = if active {
        Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 28)
    } else if hovered {
        Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 18)
    } else {
        Color32::TRANSPARENT
    };
    let text_color = if active || hovered {
        cyan
    } else {
        Color32::from_gray(220)
    };

    let painter = ui.painter().clone();
    painter.rect_filled(rect, egui::CornerRadius::same(3), bg);
    // 选中时左侧 2px 青色指示条，比 ✓ 字符更直观。
    if active {
        painter.rect_filled(
            egui::Rect::from_min_max(
                egui::pos2(rect.left(), rect.top() + 4.0),
                egui::pos2(rect.left() + 2.0, rect.bottom() - 4.0),
            ),
            egui::CornerRadius::same(1),
            cyan,
        );
    }

    // 右侧按钮：先画 / 先 interact，把它的 rect 让出去，避免文字盖到上面。
    // 用 ui.interact 而不是 button —— 我们要自己手画样式跟下拉行的青色风
    // 格融在一起，egui::Button 默认 padding 太大、stroke 在多行下拉里看
    // 着像异物。
    let (btn_resp, btn_left) = if let Some(btn_text) = button_label {
        // danger 模式（删除按钮）= 24×20 方块、只放一个图标；普通模式 = 48×20，
        // 放短文本（如「绑定」）。删除做小一点不抢主操作的视觉权重。
        let (btn_w, btn_h) = if button_danger {
            (24.0_f32, 20.0_f32)
        } else {
            (48.0_f32, 20.0_f32)
        };
        let btn_rect = egui::Rect::from_min_size(
            egui::pos2(rect.right() - btn_w - 8.0, rect.center().y - btn_h / 2.0),
            egui::vec2(btn_w, btn_h),
        );
        let btn_id = ui.id().with(label).with("__row_btn");
        let br = ui.interact(btn_rect, btn_id, egui::Sense::click());
        let btn_hover = br.hovered();
        // 普通按钮：青底 cyan-on-cyan；danger 按钮：透明底 + 红 hover，
        // 让用户没刻意去点的时候看起来弱化、点上去才"火起来"。
        let (btn_bg, btn_fg) = if button_danger {
            let red = Color32::from_rgb(0xef, 0x44, 0x44);
            if btn_hover {
                (
                    Color32::from_rgba_unmultiplied(0xef, 0x44, 0x44, 60),
                    red,
                )
            } else {
                (Color32::TRANSPARENT, Color32::from_gray(160))
            }
        } else if btn_hover {
            (cyan, Color32::from_rgb(8, 10, 14))
        } else {
            (
                Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 80),
                cyan,
            )
        };
        painter.rect_filled(btn_rect, egui::CornerRadius::same(3), btn_bg);
        painter.text(
            btn_rect.center(),
            egui::Align2::CENTER_CENTER,
            btn_text,
            egui::FontId::proportional(11.0),
            btn_fg,
        );
        (Some(br), btn_rect.left())
    } else {
        (None, rect.right() - 8.0)
    };

    // Label —— 用 LayoutJob 单行 + max_width 自动 ellipsis 截断；painter.text
    // 没有截断能力，长片名（"阿凡达3：火与烬 [中&英]Avatar.Fire.and.Ash..."）
    // 会糊出菜单边界。max_rows=1 + break_anywhere=true 是 egui 0.32 的"单行
    // 截断带省略号"标准姿势。
    let label_left = rect.left() + 12.0;
    let max_text_width = (btn_left - label_left - 8.0).max(40.0);
    let mut job = egui::text::LayoutJob::single_section(
        label.to_string(),
        egui::TextFormat {
            font_id: egui::FontId::proportional(12.5),
            color: text_color,
            ..Default::default()
        },
    );
    job.wrap.max_width = max_text_width;
    job.wrap.max_rows = 1;
    job.wrap.break_anywhere = true;
    let galley = ui.fonts(|f| f.layout_job(job));
    let text_y = rect.center().y - galley.size().y / 2.0;
    painter.galley(
        egui::pos2(label_left, text_y),
        galley,
        text_color,
    );

    (resp, btn_resp)
}

/// pill 按钮的 RichText 包装 —— 给 menu_button 的触发器用。
/// 颜色统一：跟 chip 按钮的非选中态保持一致（gray225），别用纯白。
fn pill_text(label: &str, _cyan: Color32, _primary: bool) -> egui::RichText {
    egui::RichText::new(label)
        .color(Color32::from_gray(225))
        .size(14.0)
}

/// 把 chip 视觉（青色细描边 + 透明底 + hover 浅青亮）注入当前 ui 的 style，
/// 这样紧接着调用 menu::menu_button(ui, ...) 弹出的触发按钮就会跟旁边
/// 手画的 chip 长得一样。封装成单独函数避免 4 处复制。
fn install_chip_style(ui: &mut egui::Ui, cyan: Color32) {
    let v = &mut ui.style_mut().visuals.widgets;
    let stroke_idle = egui::Stroke::new(
        1.0,
        Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 90),
    );
    let stroke_hover = egui::Stroke::new(1.0, cyan);
    let bg_idle = Color32::TRANSPARENT;
    let bg_hover = Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 30);
    let bg_active = Color32::from_rgba_unmultiplied(0x22, 0xd3, 0xee, 50);
    let text_idle = Color32::from_gray(225);
    let text_hover = cyan;

    let r4 = egui::CornerRadius::same(4);
    v.inactive.bg_fill = bg_idle;
    v.inactive.weak_bg_fill = bg_idle;
    v.inactive.bg_stroke = stroke_idle;
    v.inactive.fg_stroke = egui::Stroke::new(1.0, text_idle);
    v.inactive.corner_radius = r4;
    v.hovered.bg_fill = bg_hover;
    v.hovered.weak_bg_fill = bg_hover;
    v.hovered.bg_stroke = stroke_hover;
    v.hovered.fg_stroke = egui::Stroke::new(1.0, text_hover);
    v.hovered.corner_radius = r4;
    v.active.bg_fill = bg_active;
    v.active.weak_bg_fill = bg_active;
    v.active.bg_stroke = stroke_hover;
    v.active.fg_stroke = egui::Stroke::new(1.0, text_hover);
    v.active.corner_radius = r4;
    v.open.bg_fill = bg_active;
    v.open.weak_bg_fill = bg_active;
    v.open.bg_stroke = stroke_hover;
    v.open.fg_stroke = egui::Stroke::new(1.0, text_hover);
    v.open.corner_radius = r4;
    // 顺手把按钮内边距调成 chip 风格 —— egui 默认是 (4,2) 偏紧。
    ui.spacing_mut().button_padding = egui::vec2(12.0, 7.0);
}

/// 胶囊按钮：青色边 + 透明底；激活态填青色背景。M3.6 第一稿用，等用户拍板视觉再调。
fn draw_pill_button(
    ui: &mut egui::Ui,
    label: &str,
    cyan: Color32,
    primary: bool,
    on_click: impl FnOnce(),
) {
    let (fill, text_color, stroke) = if primary {
        (
            cyan.gamma_multiply(0.18),
            cyan,
            egui::Stroke::new(1.0, cyan.gamma_multiply(0.7)),
        )
    } else {
        (
            Color32::from_rgba_unmultiplied(255, 255, 255, 14),
            Color32::from_gray(220),
            egui::Stroke::new(1.0, Color32::from_rgba_unmultiplied(255, 255, 255, 30)),
        )
    };
    let resp = egui::Frame::default()
        .fill(fill)
        .stroke(stroke)
        .corner_radius(egui::CornerRadius::same(6))
        .inner_margin(egui::Margin {
            left: 14,
            right: 14,
            top: 6,
            bottom: 6,
        })
        .show(ui, |ui| {
            ui.label(
                egui::RichText::new(label)
                    .color(text_color)
                    .size(12.0)
                    .strong(),
            );
        });
    let interact = ui.interact(
        resp.response.rect,
        ui.id().with(("pill", label)),
        egui::Sense::click(),
    );
    if interact.clicked() {
        on_click();
    }
}

/// 右侧详情面板：影片标题 + 当前集 + 集数网格；电影则列出片源。
/// 视觉参考 web Player.tsx 的 350px 黑底面板。
fn draw_details_panel(
    ui: &mut egui::Ui,
    state: &PlayerState,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    let movie = match state.movie.as_ref() {
        Some(m) => m,
        None => {
            ui.add_space(16.0);
            ui.vertical_centered(|ui| {
                ui.label(
                    egui::RichText::new(if state.filename.is_empty() {
                        "正在加载..."
                    } else {
                        &state.filename
                    })
                    .color(Color32::from_gray(180)),
                );
            });
            return;
        }
    };

    // ---- 标题区 ----------------------------------------------------
    egui::Frame::default()
        .inner_margin(egui::Margin {
            left: 18,
            right: 18,
            top: 18,
            bottom: 14,
        })
        .show(ui, |ui| {
            ui.label(
                egui::RichText::new(&movie.title)
                    .color(Color32::WHITE)
                    .size(17.0)
                    .strong(),
            );
            // 副标题：原片名 / 年份 一行
            ui.horizontal_wrapped(|ui| {
                if let Some(orig) = movie
                    .original_title
                    .as_ref()
                    .filter(|s| !s.is_empty() && **s != movie.title)
                {
                    ui.label(
                        egui::RichText::new(orig)
                            .color(Color32::from_gray(140))
                            .size(11.0),
                    );
                }
                if let Some(year) = movie.year {
                    ui.label(
                        egui::RichText::new(format!("· {year}"))
                            .color(Color32::from_gray(120))
                            .size(11.0),
                    );
                }
            });
        });

    // 标题区下分隔线
    ui.painter().hline(
        ui.max_rect().x_range(),
        ui.cursor().min.y,
        egui::Stroke::new(
            1.0,
            Color32::from_rgba_unmultiplied(255, 255, 255, 18),
        ),
    );

    // ---- 季 tab 行（仅当后端给了 ≥ 2 个 seasons）----------------
    // effective_season 决定 episode grid 应该过滤哪些 resource_ids。
    // 优先级：state.active_season > 当前播放资源所在的季 > seasons[0]
    let effective_season: Option<i32> = if movie.seasons.len() >= 2 {
        state
            .active_season
            .or_else(|| {
                let cur = state.current_resource_id.as_deref()?;
                movie
                    .seasons
                    .iter()
                    .find(|sg| sg.resource_ids.iter().any(|id| id == cur))
                    .map(|sg| sg.season)
            })
            .or_else(|| movie.seasons.first().map(|sg| sg.season))
    } else {
        None
    };

    if movie.seasons.len() >= 2 {
        // 多季用 ComboBox（下拉单选）而不是 horizontal_wrapped tab。
        // 面板只有 280–350px 宽，超过 4 季就会换行成乱七八糟的方阵；
        // web 端能放横向滚动 + 「更多」抽屉是因为有 2/3 屏宽，PC 这边不行。
        // 单行下拉一次到位：当前季高亮，点开是完整列表，行内带「当前播放」
        // 标记（▶ 三角符），跟 web 端 isPlaying 同款语义。
        let active_label = movie
            .seasons
            .iter()
            .find(|sg| Some(sg.season) == effective_season)
            .map(|sg| sg.display_title.clone())
            .unwrap_or_else(|| "选择季".to_string());
        let playing_season = state
            .current_resource_id
            .as_deref()
            .and_then(|cur| {
                movie
                    .seasons
                    .iter()
                    .find(|sg| sg.resource_ids.iter().any(|id| id == cur))
                    .map(|sg| sg.season)
            });
        egui::Frame::default()
            .inner_margin(egui::Margin {
                left: 14,
                right: 14,
                top: 10,
                bottom: 10,
            })
            .show(ui, |ui| {
                ui.horizontal(|ui| {
                    egui::ComboBox::from_id_salt("season_picker")
                        .width(ui.available_width() - 4.0)
                        .selected_text(
                            egui::RichText::new(&active_label).color(cyan).size(12.0),
                        )
                        .show_ui(ui, |ui| {
                            ui.set_min_width(180.0);
                            for sg in &movie.seasons {
                                let is_active = effective_season == Some(sg.season);
                                let is_playing = playing_season == Some(sg.season);
                                let line_color = if is_playing {
                                    cyan
                                } else if is_active {
                                    Color32::WHITE
                                } else {
                                    Color32::from_gray(200)
                                };
                                let prefix = if is_playing { "▶ " } else { "   " };
                                let resp = ui.selectable_label(
                                    is_active,
                                    egui::RichText::new(format!(
                                        "{prefix}{}",
                                        sg.display_title
                                    ))
                                    .color(line_color)
                                    .size(12.0),
                                );
                                if resp.clicked() && !is_active {
                                    actions.push(Action::SetSeason(sg.season));
                                }
                            }
                        });
                });
            });
        ui.painter().hline(
            ui.max_rect().x_range(),
            ui.cursor().min.y,
            egui::Stroke::new(
                1.0,
                Color32::from_rgba_unmultiplied(255, 255, 255, 12),
            ),
        );
    }

    // ---- 集数 / 电影片源（滚动）-----------------------------------
    // 关键：side_panel 的可用宽度（panel_w - 滚动条预留 ~16px）必须显式
    // 传给 ScrollArea 内的子 ui，否则 ScrollArea 会把水平方向算成无界，
    // 内部的 horizontal_wrapped / Label::wrap 拿不到 wrap 边界，badge /
    // 文件名就直接溢出 panel 右边沿。`max_width` + 内层 set_width 双锁。
    let panel_inner_w = (ui.available_width() - 16.0).max(60.0);
    egui::ScrollArea::vertical()
        .auto_shrink([false; 2])
        .max_width(panel_inner_w)
        .show(ui, |ui| {
            ui.set_width(panel_inner_w);
            egui::Frame::default()
                .inner_margin(egui::Margin {
                    left: 14,
                    right: 14,
                    top: 14,
                    bottom: 14,
                })
                .show(ui, |ui| {
                    draw_resource_groups(ui, state, movie, effective_season, actions, cyan);
                });
        });
}

/// 把 resources 按 episode 分组：同一集的多个画质合到一起，按集数排列；
/// 单集 / 多集都用同一份代码。本函数布局：
///   - 剧集：5 列方块网格，每个方块显示集数，当前播放集高亮；
///     当前集的片源在底部控制栏的片源菜单里切换（draw_source_menu）
///   - 电影 / 单文件内容：直接铺平显示「源切换」列表
fn draw_resource_groups(
    ui: &mut egui::Ui,
    state: &PlayerState,
    movie: &crate::native_player::meta::MovieMeta,
    season_filter: Option<i32>,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    if movie.resources.is_empty() {
        ui.label(
            egui::RichText::new("没有可播放的资源")
                .color(Color32::from_gray(120))
                .italics(),
        );
        return;
    }

    // 当 effective_season 有值时，先用对应 SeasonMeta.resource_ids 把
    // movie.resources 限定到那一季——其余季的资源在网格里直接消失。
    // 没匹配到 season（比如电影、只有 standalone 组）就不过滤。
    let allowed_ids: Option<std::collections::HashSet<&str>> = season_filter.and_then(|s| {
        movie.seasons.iter().find(|sg| sg.season == s).map(|sg| {
            sg.resource_ids
                .iter()
                .map(|id| id.as_str())
                .collect::<std::collections::HashSet<_>>()
        })
    });
    let pending_season = season_filter.filter(|s| movie.seasons.iter().any(|sg| sg.season == *s && !sg.loaded));
    if let Some(season) = pending_season {
        match state.season_loads.get(&season).map(|l| l.failure()) {
            Some(Some(message)) => {
                if ui.button(format!("{message}，点击重试")).clicked() {
                    actions.push(Action::SetSeason(season));
                }
            }
            loading => {
                // 当前季未加载且没有在途请求（例如启动数据没带上）时补发一次。
                if loading.is_none() {
                    actions.push(Action::SetSeason(season));
                }
                ui.label(egui::RichText::new("正在加载本季…").color(Color32::from_gray(140)).size(12.0));
            }
        }
        return;
    }
    let filtered: Vec<&crate::native_player::meta::ResourceMeta> = match &allowed_ids {
        Some(set) => movie
            .resources
            .iter()
            .filter(|r| set.contains(r.id.as_str()))
            .collect(),
        None => movie.resources.iter().collect(),
    };
    if filtered.is_empty() {
        ui.label(
            egui::RichText::new("当前季没有可播放的资源")
                .color(Color32::from_gray(120))
                .italics(),
        );
        return;
    }

    // 按 episode 标签分组（None 也就是单文件电影会进 "movie" 分组）
    use std::collections::BTreeMap;
    let mut groups: BTreeMap<EpKey, Vec<&crate::native_player::meta::ResourceMeta>> =
        BTreeMap::new();
    for r in &filtered {
        let key = resource_ep_key(r);
        groups.entry(key).or_default().push(*r);
    }

    let total = groups.len();
    let active_id = state.current_resource_id.as_deref();

    // ---- 集数标题 ----
    ui.horizontal(|ui| {
        ui.label(
            egui::RichText::new(if total == 1 && groups.contains_key(&EpKey::Movie) { "正片" } else { "剧集" })
                .color(Color32::from_gray(180))
                .size(11.0)
                .strong(),
        );
        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
            ui.label(
                egui::RichText::new(format!("{total} 项"))
                    .color(Color32::from_gray(120))
                    .size(10.0)
                    .monospace(),
            );
        });
    });
    ui.add_space(10.0);

    if !is_series(movie) {
        // 电影：直接列出源
        if let Some((_k, sources)) = groups.iter().next() {
            for src in sources {
                draw_source_row(ui, src, active_id == Some(src.id.as_str()), actions, cyan);
                ui.add_space(8.0);
            }
        }
        return;
    }

    // ---- 集数方块网格 ----
    // egui ScrollArea 会在右侧自己塞滚动条，但 available_width() 不一定
    // 帮我们扣掉那点宽度——结果就是网格右列被滚动条吃掉一截。这里手工
    // 留 14px buffer（≈ scrollbar 宽 + 一点呼吸感），再算单元格尺寸。
    let total_w = (ui.available_width() - 14.0).max(0.0);
    let gap = 5.0_f32;
    // 方块边长夹在 [MIN_CELL, MAX_CELL]。逻辑：先按「能塞下几个最小格」定
    // 列数（窗口越宽列越多，封顶 5 列），再用列数反推单格宽度，并 clamp 到
    // 上下限。给上限是关键——之前没封顶，窄面板降到 3 列后每格被撑到很大很
    // 肿；现在超过 MAX_CELL 就留白不再放大，方块大小始终克制。
    const MIN_CELL: f32 = 46.0;
    const MAX_CELL: f32 = 60.0;
    let fit_cols = (((total_w + gap) / (MIN_CELL + gap)).floor() as usize).clamp(1, 5);
    let cols = fit_cols.min(total.max(1));
    let raw_cell = (total_w - gap * (cols as f32 - 1.0)) / cols as f32;
    let cell = raw_cell.floor().clamp(MIN_CELL, MAX_CELL);
    // 正方形方块 —— 对标 web，高=宽。之前压成扁矩形（高 0.82×宽）显得粗笨。
    let cell_h = cell;

    let entries: Vec<(EpKey, &Vec<&crate::native_player::meta::ResourceMeta>)> =
        groups.iter().map(|(k, v)| (k.clone(), v)).collect();

    // ---- 分段（每段 30 集，与 web 端一致）----
    // 集数多时把网格切成 1-30 / 31-60 ... 段，上方画段 tab。段内仍按上面
    // 算好的列数/尺寸渲染。page 取 state.episode_page，但夹紧到有效范围
    // （切季后段数可能变少，避免越界空白）。
    const EPISODES_PER_PAGE: usize = 30;
    let total_pages = entries.len().div_ceil(EPISODES_PER_PAGE).max(1);
    let page = state.episode_page.min(total_pages - 1);
    if total_pages > 1 {
        ui.horizontal_wrapped(|ui| {
            for p in 0..total_pages {
                let start = p * EPISODES_PER_PAGE + 1;
                let end = ((p + 1) * EPISODES_PER_PAGE).min(entries.len());
                let seg_label = format!("{start}-{end}");
                let seg_active = p == page;
                let (rect, resp) = ui.allocate_exact_size(
                    egui::vec2(64.0, 26.0),
                    egui::Sense::click(),
                );
                let hovered = resp.hovered();
                let (fill, border, txt) = if seg_active {
                    (cyan.gamma_multiply(0.22), cyan, cyan)
                } else if hovered {
                    (
                        cyan.gamma_multiply(0.10),
                        cyan.gamma_multiply(0.7),
                        Color32::WHITE,
                    )
                } else {
                    (
                        Color32::from_rgba_unmultiplied(255, 255, 255, 12),
                        Color32::from_rgba_unmultiplied(255, 255, 255, 26),
                        Color32::from_gray(200),
                    )
                };
                let painter = ui.painter();
                painter.rect(
                    rect,
                    egui::CornerRadius::same(6),
                    fill,
                    egui::Stroke::new(if seg_active { 1.5 } else { 1.0 }, border),
                    egui::StrokeKind::Inside,
                );
                painter.text(
                    rect.center(),
                    egui::Align2::CENTER_CENTER,
                    &seg_label,
                    egui::FontId::monospace(12.0),
                    txt,
                );
                if hovered {
                    ui.ctx().set_cursor_icon(egui::CursorIcon::PointingHand);
                }
                if resp.clicked() && !seg_active {
                    actions.push(Action::SetEpisodePage(p));
                }
                ui.add_space(6.0);
            }
        });
        ui.add_space(12.0);
    }

    let page_start = page * EPISODES_PER_PAGE;
    let page_end = (page_start + EPISODES_PER_PAGE).min(entries.len());
    let page_entries = &entries[page_start..page_end];

    // Keep titled rows in numeric order, including negative and zero episodes.
    let mut remaining = page_entries;
    while !remaining.is_empty() {
        let compact = remaining.iter().take(cols).take_while(|(key, sources)| {
            !matches!(key, EpKey::Special(_)) && !sources.iter().any(|r| r.episode_title.is_some())
        }).count();
        let (chunk, rest) = remaining.split_at(compact.max(1));
        remaining = rest;
        ui.horizontal(|ui| {
            for (k, sources) in chunk {
                let label = match k {
                    EpKey::Number(n) => sources.iter()
                        .find_map(|src| src.episode_title.clone())
                        .unwrap_or_else(|| n.to_string()),
                    EpKey::Label(s) | EpKey::Special(s) => s.clone(),
                    EpKey::Movie => "正片".to_string(),
                };
                let cell = if compact == 0 { total_w.max(MIN_CELL) } else { cell };
                // 按资源判断而非集号，浏览其他季时同集号的方块不会误亮。
                let is_active = sources.iter().any(|src| active_id == Some(src.id.as_str()));
                let playable = !sources[0].url.is_empty();

                // egui 即时模式：先 allocate 出固定尺寸的交互区并拿到本帧的
                // hover / 按下状态，再按状态绘制——这样鼠标移上去能立刻变色、
                // 按下有回馈。之前的写法是先画 Frame 再 interact，状态永远慢
                // 一帧且根本没接到绘制里，所以「死板、没触感」。
                let (rect, resp) = ui.allocate_exact_size(
                    egui::vec2(cell, cell_h),
                    if playable {
                        egui::Sense::click()
                    } else {
                        egui::Sense::hover()
                    },
                );
                let hovered = resp.hovered() && playable;
                let pressed = resp.is_pointer_button_down_on() && playable;

                // 配色三态。对标 web 那种「深邃黑 + 微立体」高端质感：
                // 默认块底色压到接近纯黑（比面板背景只亮一点点），靠这点明度差
                // 在更黑的背景上「浮起」；顶部再补一道极淡高光边制造凸起感。
                // 之前用中灰 rgb(42,45,52) 显得惨白发平，就是底色太亮了。
                let (fill, border, border_w, text_color) = if is_active {
                    (cyan.gamma_multiply(0.22), cyan, 1.4, cyan)
                } else if pressed {
                    (
                        Color32::from_rgb(16, 18, 22),
                        cyan.gamma_multiply(0.7),
                        1.2,
                        Color32::from_gray(235),
                    )
                } else if hovered {
                    (
                        Color32::from_rgb(34, 38, 46),
                        cyan.gamma_multiply(0.6),
                        1.2,
                        Color32::from_gray(245),
                    )
                } else {
                    (
                        Color32::from_rgb(24, 26, 31),
                        Color32::from_rgba_unmultiplied(255, 255, 255, 16),
                        1.0,
                        Color32::from_gray(200),
                    )
                };

                let painter = ui.painter();
                let radius = egui::CornerRadius::same(12);
                // 按下时下沉 1px（按进去），hover 时上浮 2px（抬起来）——配合
                // 下方投影，鼠标移上去方块「动一下」浮起，松开/按下回落，告别死板。
                let draw_rect = if pressed {
                    rect.translate(egui::vec2(0.0, 1.0))
                } else if hovered {
                    rect.translate(egui::vec2(0.0, -2.0))
                } else {
                    rect
                };

                // 投影：每块默认在下方落一层「比背景更黑」的软影，让方块从面板
                // 浮起——这是 web 那种立体感的真正来源（暗背景上的暗投影 + 块本身
                // 略亮）。hover/active 时投影转青色辉光、更明显；hover 上浮后影子
                // 落在原位下方，拉开距离更显「抬起」。
                if !pressed {
                    let (shadow_col, dy) = if hovered {
                        (cyan.gamma_multiply(0.16), 4.0)
                    } else if is_active {
                        (cyan.gamma_multiply(0.20), 2.5)
                    } else {
                        (Color32::from_rgba_unmultiplied(0, 0, 0, 130), 2.0)
                    };
                    let shadow = draw_rect.translate(egui::vec2(0.0, dy));
                    painter.rect_filled(shadow, radius, shadow_col);
                }

                painter.rect(
                    draw_rect,
                    radius,
                    fill,
                    egui::Stroke::new(border_w, border),
                    egui::StrokeKind::Inside,
                );
                // 顶部一道极淡高光边：模拟从上方来的光打在凸起方块的上沿，
                // 是「凸起而非凹陷」的关键。非激活态才画，且非常克制（alpha 低），
                // 避免又变成之前那种发白发脏。
                if !is_active {
                    let hi_alpha = if hovered { 40 } else { 22 };
                    let hi_rect = egui::Rect::from_min_max(
                        egui::pos2(draw_rect.min.x + 7.0, draw_rect.min.y + 1.0),
                        egui::pos2(draw_rect.max.x - 7.0, draw_rect.min.y + 2.0),
                    );
                    painter.rect_filled(
                        hi_rect,
                        egui::CornerRadius::same(1),
                        Color32::from_rgba_unmultiplied(255, 255, 255, hi_alpha),
                    );
                }
                let mut job = egui::text::LayoutJob::simple(
                    label.clone(), egui::FontId::proportional(13.0), text_color, cell - 6.0,
                );
                job.wrap.max_rows = 2;
                job.wrap.break_anywhere = true;
                job.halign = egui::Align::Center;
                let galley = painter.layout_job(job);
                let origin = draw_rect.center() - galley.rect.center().to_vec2();
                painter.galley(origin, galley, text_color);
                let resp = resp.on_hover_text(&label);
                if hovered {
                    ui.ctx().set_cursor_icon(egui::CursorIcon::PointingHand);
                }

                if resp.clicked() && !is_active && playable {
                    actions.push(Action::SwitchResource {
                        id: sources[0].id.clone(),
                        url: sources[0].url.clone(),
                    });
                }
                if chunk.last().map(|(lk, _)| lk) != Some(k) {
                    ui.add_space(gap);
                }
            }
        });
        ui.add_space(gap);
    }
}

/// 一条「源」行：状态/存储源/大小 → 文件名 → 规格，整行可点切源。
///
/// 2026-12 改版（替换旧的「青色描边卡片 + 彩色 badge 堆叠」）：
///   - 不再画任何描边，靠三档深色填充分层：常态极暗、悬停稍亮、当前播放最亮。
///   - 当前播放 = 左侧一条 3px 强调竖条 +「正在播放」小字，强调色只出现在这两处，
///     扫一眼就能在多条源里定位，又不会整块发青。
///   - 技术参数（2026-12-12 调整）：每个参数一枚按类别着色的标签，配色取自网页版
///     （分辨率青、HDR/杜比视界黄、杜比/全景声紫、片源格式蓝，编码等中性灰），
///     类别顺序固定，便于多条片源纵向比较。见 draw_spec_chips。
///   - 文件名最多两行，超出以省略号收尾；被截断时悬停整行显示完整文件名。
///   - 存储源（ALIST 等）和文件大小降级为首行的次要信息。
fn draw_source_row(
    ui: &mut egui::Ui,
    res: &crate::native_player::meta::ResourceMeta,
    is_active: bool,
    actions: &mut Vec<Action>,
    cyan: Color32,
) {
    // ScrollArea 内 max_rect 水平方向可能是 +∞，所有宽度都从 available_width
    // 显式算出来（原因见旧实现注释 / draw_resource_groups）。
    const PAD_L: i8 = 14;
    const PAD_R: i8 = 12;
    const PAD_Y: i8 = 10;
    let row_w = ui.available_width().max(80.0);
    let inner_w = (row_w - PAD_L as f32 - PAD_R as f32).max(40.0);

    let playable = !res.url.is_empty();
    let clickable = playable && !is_active;
    let row_id = ui.id().with(("src", &res.id));
    // 即时模式下本帧的 hover 要等布局完才知道；文字颜色用上一帧的 hover 状态，
    // 背景则用本帧的真实状态（Frame::begin 预留了背景位，最后再填）。
    let prev_hover = clickable
        && ui
            .ctx()
            .read_response(row_id)
            .is_some_and(|r| r.hovered());

    let accent = cyan.gamma_multiply(0.9);
    let title_color = if !playable {
        Color32::from_gray(115)
    } else if is_active {
        Color32::from_gray(245)
    } else if prev_hover {
        Color32::from_gray(235)
    } else {
        Color32::from_gray(200)
    };
    let meta_color = Color32::from_gray(125);

    let title_text: String = res
        .display_label
        .as_deref()
        .filter(|s| !s.is_empty())
        .or_else(|| {
            let f = res.filename.as_str();
            if f.is_empty() { None } else { Some(f) }
        })
        .or_else(|| res.quality_label.as_deref().filter(|s| !s.is_empty()))
        .unwrap_or("未命名源")
        .to_owned();

    let mut prepared = egui::Frame::new()
        .corner_radius(egui::CornerRadius::same(8))
        .inner_margin(egui::Margin {
            left: PAD_L,
            right: PAD_R,
            top: PAD_Y,
            bottom: PAD_Y,
        })
        .begin(ui);

    let title_elided: bool;
    {
        let ui = &mut prepared.content_ui;
        ui.set_min_width(inner_w);
        ui.set_max_width(inner_w);
        ui.spacing_mut().item_spacing.y = 5.0;

        // ---- 第一行：状态 · 存储源 ……… 大小 ----
        let storage = res
            .storage_source
            .as_deref()
            .filter(|s| !s.is_empty())
            .map(|s| s.to_uppercase());
        let size_text = res
            .size_bytes
            .map(|sz| format!("{:.2} GB", sz as f64 / 1024.0 / 1024.0 / 1024.0));
        if is_active || !playable || storage.is_some() || size_text.is_some() {
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = 8.0;
                if is_active {
                    ui.label(
                        egui::RichText::new("正在播放")
                            .color(accent)
                            .size(10.5)
                            .strong(),
                    );
                } else if !playable {
                    ui.label(
                        egui::RichText::new("不可播放")
                            .color(Color32::from_gray(110))
                            .size(10.5),
                    );
                }
                if let Some(s) = &storage {
                    ui.label(
                        egui::RichText::new(s)
                            .color(meta_color)
                            .size(10.0)
                            .monospace(),
                    );
                }
                if let Some(sz) = &size_text {
                    ui.with_layout(
                        egui::Layout::right_to_left(egui::Align::Center),
                        |ui| {
                            ui.label(
                                egui::RichText::new(sz)
                                    .color(meta_color)
                                    .size(10.0)
                                    .monospace(),
                            );
                        },
                    );
                }
            });
        }

        // ---- 第二行：文件名，最多两行 + 省略号 ----
        // 文件名多为「A.B.C.2016.2160p...」无空格，必须 break_anywhere。
        let mut job = egui::text::LayoutJob::single_section(
            title_text.clone(),
            egui::TextFormat {
                font_id: egui::FontId::proportional(13.0),
                color: title_color,
                ..Default::default()
            },
        );
        job.wrap = egui::text::TextWrapping {
            max_width: inner_w,
            max_rows: 2,
            break_anywhere: true,
            overflow_character: Some('…'),
        };
        let galley = ui.fonts(|f| f.layout_job(job));
        title_elided = galley.elided;
        ui.add(egui::Label::new(galley).selectable(false));

        // ---- 第三行：技术参数，按类别着色的标签 ----
        if !res.badges.is_empty() {
            draw_spec_chips(ui, &res.badges, inner_w);
        }
    }

    let outer = prepared.allocate_space(ui);
    let resp = ui.interact(
        outer.rect,
        row_id,
        if clickable {
            egui::Sense::click()
        } else {
            egui::Sense::hover()
        },
    );
    let hovered = clickable && resp.hovered();
    let pressed = clickable && resp.is_pointer_button_down_on();

    prepared.frame.fill = if is_active {
        Color32::from_rgba_unmultiplied(255, 255, 255, 16)
    } else if pressed {
        Color32::from_rgba_unmultiplied(255, 255, 255, 6)
    } else if hovered {
        Color32::from_rgba_unmultiplied(255, 255, 255, 11)
    } else {
        Color32::from_rgba_unmultiplied(255, 255, 255, 5)
    };
    prepared.paint(ui);

    // 当前播放的强调竖条，画在左内边距里，不压内容。
    if is_active {
        let r = outer.rect;
        let bar = egui::Rect::from_min_max(
            egui::pos2(r.min.x + 5.0, r.min.y + 9.0),
            egui::pos2(r.min.x + 8.0, r.max.y - 9.0),
        );
        ui.painter()
            .rect_filled(bar, egui::CornerRadius::same(2), accent);
    }

    if hovered {
        ui.ctx().set_cursor_icon(egui::CursorIcon::PointingHand);
    }
    if resp.clicked() && clickable {
        actions.push(Action::SwitchResource {
            id: res.id.clone(),
            url: res.url.clone(),
        });
    }
    if title_elided {
        resp.on_hover_text(title_text);
    }
}

/// 技术参数分类。排序即显示顺序：发烧友比较片源时最先看分辨率，其次动态范围、
/// 音轨、片源格式，编码和其他信息放最后。
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
enum SpecKind {
    Resolution,
    DynamicRange,
    AudioPremium,
    Source,
    AudioBasic,
    Codec,
    Other,
}

fn classify_spec(raw: &str) -> SpecKind {
    let u = raw.to_uppercase();
    let has = |k: &str| u.contains(k);
    if has("8K") || has("4K") || has("2160P") || has("1440P") || has("1080P") || has("1080I")
        || has("720P") || has("576P") || has("480P") || has("UHD 4K")
    {
        SpecKind::Resolution
    } else if has("HDR") || has("DOLBY VISION") || has("VISION") || u == "DV" || has("DOVI")
        || has("HLG") || u == "SDR"
    {
        SpecKind::DynamicRange
    } else if has("ATMOS") || has("TRUEHD") || has("DTS") || has("DOLBY") || has("FLAC")
        || has("LPCM") || has("PCM") || has("AURO")
    {
        SpecKind::AudioPremium
    } else if has("AAC") || has("AC3") || has("EAC3") || has("E-AC3") || has("DD+")
        || has("OPUS") || has("MP3") || has("VORBIS")
    {
        SpecKind::AudioBasic
    } else if has("REMUX") || has("BLU-RAY") || has("BLURAY") || has("BDRIP") || has("WEB-DL")
        || has("WEBDL") || has("WEBRIP") || has("HDTV") || has("DVD") || has("UHD BD")
        || has("ISO")
    {
        SpecKind::Source
    } else if has("HEVC") || has("H.265") || has("H265") || has("X265") || has("AVC")
        || has("H.264") || has("H264") || has("X264") || has("AV1") || has("VP9")
        || has("10BIT") || has("10-BIT")
    {
        SpecKind::Codec
    } else {
        SpecKind::Other
    }
}

/// (文字色, 填充, 描边)。主色取自网页版 Player.tsx 的片源 badge：
/// 分辨率青 #00f3ff、HDR/杜比视界黄 rgb(245,240,11)、杜比/全景声紫 rgb(199,34,238)。
/// 片源格式用蓝区分于分辨率；编码 / 普通音轨 / 其他保持中性灰，不抢视线。
/// 紫色在深底上偏暗，文字色向白提亮一档保证可读；不加辉光，只用低透明填充 + 细描边。
fn spec_palette(kind: SpecKind, raw: &str) -> (Color32, Color32, Color32) {
    let tint = |c: Color32, text: Color32, fill_a: f32, stroke_a: f32| {
        (text, c.gamma_multiply(fill_a), c.gamma_multiply(stroke_a))
    };
    match kind {
        SpecKind::Resolution => {
            let c = Color32::from_rgb(0x00, 0xf3, 0xff);
            let u = raw.to_uppercase();
            let top = u.contains("4K") || u.contains("2160") || u.contains("8K");
            if top {
                tint(c, c, 0.20, 0.60)
            } else {
                tint(c, Color32::from_rgb(150, 236, 245), 0.11, 0.35)
            }
        }
        SpecKind::DynamicRange => {
            if raw.trim().eq_ignore_ascii_case("SDR") {
                neutral_spec()
            } else {
                let c = Color32::from_rgb(245, 240, 11);
                tint(c, Color32::from_rgb(248, 242, 90), 0.13, 0.50)
            }
        }
        SpecKind::AudioPremium => {
            let c = Color32::from_rgb(199, 34, 238);
            tint(c, Color32::from_rgb(226, 140, 250), 0.16, 0.55)
        }
        SpecKind::Source => {
            let c = Color32::from_rgb(0x60, 0xa5, 0xfa);
            if raw.to_uppercase().contains("REMUX") {
                tint(c, Color32::from_rgb(150, 195, 252), 0.18, 0.55)
            } else {
                tint(c, Color32::from_rgb(150, 195, 252), 0.10, 0.35)
            }
        }
        SpecKind::AudioBasic | SpecKind::Codec | SpecKind::Other => neutral_spec(),
    }
}

fn neutral_spec() -> (Color32, Color32, Color32) {
    (
        Color32::from_gray(185),
        Color32::from_rgba_unmultiplied(255, 255, 255, 10),
        Color32::from_rgba_unmultiplied(255, 255, 255, 30),
    )
}

/// 规格区：每个参数一枚按类别着色的标签，类别顺序固定（分辨率 → 动态范围 →
/// 音轨 → 片源格式 → 编码/其他），多条片源上下排列时同类参数落在相近位置，
/// 方便纵向比较。
///
/// 全部手工测量 + 手工绘制：ScrollArea 内 egui 的自动换行拿不到正确右边界
/// （见 draw_resource_groups 注释），所以这里按 max_w 自己分行，单枚标签
/// 超过整行宽度时截断加省略号，悬停整行可看到完整文件名，标签文本保持原样。
fn draw_spec_chips(ui: &mut egui::Ui, badges: &[String], max_w: f32) {
    const PAD_X: f32 = 7.0;
    const CHIP_H: f32 = 20.0;
    const GAP_X: f32 = 5.0;
    const GAP_Y: f32 = 5.0;

    let mut items: Vec<(SpecKind, &str)> = badges
        .iter()
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .map(|s| (classify_spec(s), s))
        .collect();
    if items.is_empty() {
        return;
    }
    items.sort_by_key(|(k, _)| *k); // 稳定排序，同类保持原顺序

    let text_max = (max_w - PAD_X * 2.0).max(20.0);
    let chips: Vec<(std::sync::Arc<egui::Galley>, Color32, Color32)> = ui.fonts(|fonts| {
        items
            .iter()
            .map(|(kind, s)| {
                let (text, fill, stroke) = spec_palette(*kind, s);
                let size = if *kind == SpecKind::Resolution { 12.0 } else { 11.0 };
                let mut job = egui::text::LayoutJob::single_section(
                    (*s).to_owned(),
                    egui::TextFormat {
                        font_id: egui::FontId::proportional(size),
                        color: text,
                        ..Default::default()
                    },
                );
                job.wrap = egui::text::TextWrapping {
                    max_width: text_max,
                    max_rows: 1,
                    break_anywhere: true,
                    overflow_character: Some('…'),
                };
                (fonts.layout_job(job), fill, stroke)
            })
            .collect()
    });

    // 分行
    let mut rows: Vec<Vec<usize>> = vec![Vec::new()];
    let mut used = 0.0_f32;
    for (i, (g, _, _)) in chips.iter().enumerate() {
        let w = g.size().x + PAD_X * 2.0;
        let row = rows.last_mut().unwrap();
        if !row.is_empty() && used + GAP_X + w > max_w {
            rows.push(vec![i]);
            used = w;
        } else {
            if !row.is_empty() {
                used += GAP_X;
            }
            row.push(i);
            used += w;
        }
    }

    let total_h = rows.len() as f32 * CHIP_H + (rows.len() as f32 - 1.0) * GAP_Y;
    let (rect, _) = ui.allocate_exact_size(egui::vec2(max_w, total_h), egui::Sense::hover());
    if !ui.is_rect_visible(rect) {
        return;
    }
    let painter = ui.painter();
    let mut y = rect.min.y;
    for row in &rows {
        let mut x = rect.min.x;
        for &i in row {
            let (g, fill, stroke) = &chips[i];
            let w = g.size().x + PAD_X * 2.0;
            let chip = egui::Rect::from_min_size(egui::pos2(x, y), egui::vec2(w, CHIP_H));
            painter.rect(
                chip,
                egui::CornerRadius::same(4),
                *fill,
                egui::Stroke::new(1.0, *stroke),
                egui::StrokeKind::Inside,
            );
            let text_pos = egui::pos2(chip.min.x + PAD_X, chip.center().y - g.size().y / 2.0);
            painter.galley(text_pos, g.clone(), Color32::WHITE);
            x += w + GAP_X;
        }
        y += CHIP_H + GAP_Y;
    }
}

/// 集数排序键。`Number` 走自然数序，`Label`（特别篇 / SP / OVA 等）走
/// 字典序，`Movie` 留给电影/单文件，永远在最前面。
#[derive(Debug, Clone, Eq, PartialEq, Ord, PartialOrd)]
enum EpKey {
    Movie,
    Number(i32),
    Label(String),
    Special(String),
}

fn format_time(seconds: f64) -> String {
    if !seconds.is_finite() || seconds < 0.0 {
        return "00:00".into();
    }
    let total = seconds as i64;
    let h = total / 3600;
    let m = (total % 3600) / 60;
    let s = total % 60;
    if h > 0 {
        format!("{h}:{m:02}:{s:02}")
    } else {
        format!("{m:02}:{s:02}")
    }
}

fn make_theme() -> egui::Visuals {
    let mut v = egui::Visuals::dark();
    let cyan = Color32::from_rgb(0x22, 0xd3, 0xee);
    v.override_text_color = Some(Color32::WHITE);
    v.hyperlink_color = cyan;
    v.selection.bg_fill = cyan.gamma_multiply(0.4);
    v.selection.stroke = Stroke::new(1.0, cyan);
    v.widgets.hovered.bg_fill = Color32::from_rgba_unmultiplied(255, 255, 255, 30);
    v.widgets.active.bg_fill = cyan.gamma_multiply(0.5);
    v.widgets.inactive.bg_fill = Color32::from_rgba_unmultiplied(255, 255, 255, 10);
    v.widgets.inactive.fg_stroke = Stroke::new(1.0, Color32::from_gray(220));
    v
}

/// Load a Windows system CJK font + symbol/emoji fallback fonts and put
/// them at the front of both font families so 中文 / 标点 / 全角字符 /
/// ▼ / ✕ / 🔊 等都能正确渲染。msyh 缺符号/emoji 字形，没有 fallback
/// 时会显示成 □（"豆腐块"），底栏控件按钮一片抽象。
///
/// Returns None if none of the CJK fonts are present (Win10/11 默认都装
/// 了，几乎不会触发；做兜底避免 panic）。symbol/emoji fallback 缺失
/// 时静默跳过——只会回退到 □，不影响其他文本。
fn load_cjk_fonts() -> Option<FontDefinitions> {
    const CJK_CANDIDATES: &[&str] = &[
        r"C:\Windows\Fonts\msyh.ttc",
        r"C:\Windows\Fonts\msyh.ttf",
        r"C:\Windows\Fonts\simhei.ttf",
        r"C:\Windows\Fonts\simsun.ttc",
    ];
    let cjk_bytes = CJK_CANDIDATES
        .iter()
        .find_map(|p| std::fs::read(p).ok())?;

    let mut fonts = FontDefinitions::default();

    // 主 CJK 字体放最前——汉字、中文标点优先它。
    fonts.font_data.insert(
        "cjk".into(),
        Arc::new(FontData::from_owned(cjk_bytes)),
    );

    // 准备 fallback 链：CJK 主体之后立刻放 media-icons —— 因为 Segoe Fluent
    // Icons 把媒体控件图标放在 Unicode Private Use Area (E000-F8FF)，必须排
    // 在 seguisym 之前命中。否则 seguisym 会"声明拥有"这些 PUA 码点但渲染
    // 出空 glyph，结果按钮一片空白。
    let mut order: Vec<String> = vec!["cjk".into()];

    // Material-style 媒体图标 fallback：Segoe Fluent Icons (Win11) 或 Segoe
    // MDL2 Assets (Win10)。SegoeIcons.ttf 是 Win11 新名（覆盖更全）；
    // segmdl2.ttf 是老 Win10 名，作为兜底。
    let icon_candidates: &[&str] = &[
        r"C:\Windows\Fonts\SegoeIcons.ttf",
        r"C:\Windows\Fonts\segmdl2.ttf",
    ];
    if let Some(icon_bytes) = icon_candidates
        .iter()
        .find_map(|p| std::fs::read(p).ok())
    {
        fonts
            .font_data
            .insert("media-icons".into(), Arc::new(FontData::from_owned(icon_bytes)));
        order.push("media-icons".into());
    }

    // Symbol fallback：seguisym.ttf 含 ▼ ▴ ✕ ✓ 等几何符号；放在 media-icons
    // 之后，让 CJK / PUA 之外的符号能命中。
    if let Ok(sym) = std::fs::read(r"C:\Windows\Fonts\seguisym.ttf") {
        fonts
            .font_data
            .insert("sys-symbol".into(), Arc::new(FontData::from_owned(sym)));
        order.push("sys-symbol".into());
    }
    // Emoji fallback：seguiemj.ttf 含 🔊 等 emoji。egui 自身的 emoji-icon-font
    // 已经覆盖一部分，但 seguiemj 更全。失败也无所谓。
    if let Ok(emj) = std::fs::read(r"C:\Windows\Fonts\seguiemj.ttf") {
        fonts
            .font_data
            .insert("sys-emoji".into(), Arc::new(FontData::from_owned(emj)));
        order.push("sys-emoji".into());
    }

    let proportional = fonts.families.entry(FontFamily::Proportional).or_default();
    for (i, name) in order.iter().enumerate() {
        proportional.insert(i, name.clone());
    }
    let mono = fonts.families.entry(FontFamily::Monospace).or_default();
    for (i, name) in order.iter().enumerate() {
        mono.insert(i, name.clone());
    }

    Some(fonts)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::native_player::meta::MovieMeta;

    fn state(resources: serde_json::Value, seasons: serde_json::Value, current: &str) -> PlayerState {
        let movie: MovieMeta = serde_json::from_value(serde_json::json!({
            "id": "m", "title": "demo", "resources": resources, "seasons": seasons,
        }))
        .unwrap();
        PlayerState { movie: Some(movie), current_resource_id: Some(current.into()), ..Default::default() }
    }

    fn source(id: &str, episode: Option<&str>) -> serde_json::Value {
        serde_json::json!({ "id": id, "url": format!("http://127.0.0.1/{id}"), "episode": episode, "displayLabel": id, "storageSource": "alist" })
    }

    fn series(current: &str) -> PlayerState {
        state(
            serde_json::json!([
                source("a1", Some("1")), source("b1", Some("1")), source("c1", Some("1")),
                source("a2", Some("2")), source("b2", Some("2")), source("a3", Some("3")), source("s2", Some("1")),
            ]),
            serde_json::json!([
                { "season": 1, "resourceIds": ["a1", "b1", "c1", "a2", "b2", "a3"] },
                { "season": 2, "resourceIds": ["s2"] },
            ]),
            current,
        )
    }

    /// 实际画一帧界面，返回屏幕上的全部文字。
    fn texts(state: &PlayerState, source_panel_open: bool) -> Vec<String> {
        fn collect(shape: &egui::Shape, out: &mut Vec<String>) {
            match shape {
                egui::Shape::Text(text) => out.push(text.galley.text().to_string()),
                egui::Shape::Vec(shapes) => shapes.iter().for_each(|s| collect(s, out)),
                _ => {}
            }
        }
        let ctx = egui::Context::default();
        let input = || egui::RawInput {
            screen_rect: Some(egui::Rect::from_min_size(egui::Pos2::ZERO, egui::vec2(1260.0, 700.0))),
            ..Default::default()
        };
        let mut out = Vec::new();
        for _ in 0..3 {
            ctx.data_mut(|d| d.insert_temp(egui::Id::new(SOURCE_PANEL), source_panel_open));
            let frame = ctx.run(input(), |ctx| {
                draw_ui(ctx, state, true, true, &mut Vec::new(), &mut String::new(), false);
            });
            out.clear();
            frame.shapes.iter().for_each(|s| collect(&s.shape, &mut out));
        }
        out
    }

    /// 第 1 季已加载且 a1 支持云转码，第 2 季只有索引。
    fn on_demand() -> PlayerState {
        let mut cloud = source("a1", Some("1"));
        cloud["cloudTranscode"] = true.into();
        state(
            serde_json::json!([cloud, source("a2", Some("2"))]),
            serde_json::json!([
                { "season": 1, "resourceIds": ["a1", "a2"], "loaded": true },
                { "season": 2, "resourceIds": ["s1", "s2"], "loaded": false },
            ]),
            "a1",
        )
    }

    fn season_data() -> crate::native_player::meta::SeasonResources {
        serde_json::from_value(serde_json::json!({
            "resourceIds": ["s1", "s2"], "resources": [source("s1", Some("1")), source("s2", Some("2"))],
        })).unwrap()
    }

    #[test]
    fn season_loads_once_can_retry_and_then_navigates() {
        let mut state = on_demand();
        assert!(!state.begin_season_load(1), "loaded season needs no request");
        assert!(state.begin_season_load(2));
        assert!(!state.begin_season_load(2), "duplicate clicks share the pending request");
        state.active_season = Some(2);
        assert!(texts(&state, true).iter().any(|t| t.contains("正在加载本季")));
        state.finish_season_load(2, None);
        assert!(texts(&state, true).iter().any(|t| t.contains("加载失败，点击重试")));
        assert!(state.begin_season_load(2), "failure can be retried");
        state.finish_season_load(2, Some(season_data()));
        assert!(!state.begin_season_load(2));
        assert_eq!(state.current_resource_id.as_deref(), Some("a1"), "loading never changes playback");
        state.current_resource_id = Some("s1".into());
        assert_eq!(ids(derive_prev_next(&state)), (None, Some("s2".into())));
        assert_eq!(switch_start_position(&state, "s2"), 0.0);
    }

    #[test]
    fn qualities_attach_to_their_resource_and_failures_can_retry() {
        use crate::native_player::{meta::QualityMeta, qualities::QualitiesReady};
        let mut state = on_demand();
        assert!(texts(&state, false).iter().any(|t| t.contains("原画")), "menu is offered before loading");
        assert!(!state.begin_quality_load("a2"), "unsupported resources are never requested");
        assert!(state.begin_quality_load("a1"));
        assert!(!state.begin_quality_load("a1"));
        state.finish_quality_load(QualitiesReady { resource_id: "a1".into(), result: Err("获取失败".into()) });
        assert!(state.begin_quality_load("a1"));
        // 请求期间切到别的资源，结果仍落回 a1。
        state.current_resource_id = Some("a2".into());
        let quality = QualityMeta { resolution: "high".into(), label: Some("HD".into()), url: "u".into() };
        state.finish_quality_load(QualitiesReady { resource_id: "a1".into(), result: Ok(vec![quality]) });
        assert!(state.current_resource().unwrap().qualities.is_empty());
        assert!(!texts(&state, false).iter().any(|t| t.contains("原画")));
        state.current_resource_id = Some("a1".into());
        assert_eq!(state.current_resource().unwrap().qualities.len(), 1);
        assert!(!state.begin_quality_load("a1"), "fetched once per window");
    }

    #[test]
    fn seasons_without_a_loaded_flag_are_treated_as_loaded() {
        assert!(!series("a1").begin_season_load(2));
    }

    fn ids(target: (Option<(String, String)>, Option<(String, String)>)) -> (Option<String>, Option<String>) {
        (target.0.map(|t| t.0), target.1.map(|t| t.0))
    }

    #[test]
    fn episode_navigation_skips_other_sources_of_the_same_episode() {
        assert_eq!(ids(derive_prev_next(&series("a1"))), (None, Some("a2".into())));
        assert_eq!(ids(derive_prev_next(&series("c1"))), (None, Some("a2".into())));
        assert_eq!(ids(derive_prev_next(&series("b2"))), (Some("a1".into()), Some("a3".into())));
        assert_eq!(ids(derive_prev_next(&series("a3"))), (Some("a2".into()), None));
        let movie = state(serde_json::json!([source("x", None), source("y", None)]), serde_json::json!([]), "x");
        assert_eq!(ids(derive_prev_next(&movie)), (None, None));
    }

    #[test]
    fn switching_source_keeps_the_position_but_switching_episode_does_not() {
        let mut show = series("a1");
        (show.time_pos, show.duration) = (600.0, 1500.0);
        assert_eq!(switch_start_position(&show, "b1"), 600.0);
        assert_eq!(switch_start_position(&show, "a2"), 0.0);
        assert_eq!(switch_start_position(&show, "s2"), 0.0);
        // 上一个片源没加载出来（时长未知）时进度也不丢。
        show.duration = 0.0;
        assert_eq!(switch_start_position(&show, "c1"), 600.0);
        (show.time_pos, show.duration) = (1499.0, 1500.0);
        assert_eq!(switch_start_position(&show, "b1"), 0.0);
        let mut movie = state(serde_json::json!([source("x", None), source("y", None)]), serde_json::json!([]), "x");
        (movie.time_pos, movie.duration) = (600.0, 7200.0);
        assert_eq!(switch_start_position(&movie, "y"), 600.0);
    }

    #[test]
    fn sidecar_subtitles_are_labelled_external() {
        let label = |source| sub_meta_chips(Some(source), None, None, None, None)[0].0.clone();
        assert_eq!(label("sidecar"), "外挂");
        assert_eq!(label("embedded"), "内嵌");
    }

    #[test]
    fn series_sources_live_in_the_bottom_menu() {
        let button = format!("{} (3)", icons::SOURCES);
        let closed = texts(&series("b1"), false);
        assert!(closed.contains(&button), "{closed:?}");
        assert!(!closed.iter().any(|t| t == "ALIST"), "{closed:?}");
        let open = texts(&series("b1"), true);
        assert_eq!(open.iter().filter(|t| *t == "ALIST").count(), 3, "{open:?}");
        assert_eq!(open.iter().filter(|t| *t == "正在播放").count(), 1);
        // 只有一个片源时没有按钮。
        assert!(!texts(&series("a3"), true).iter().any(|t| t.contains(icons::SOURCES)));
    }

    #[test]
    fn movie_sources_stay_in_the_side_panel() {
        let movie = state(serde_json::json!([source("x", None), source("y", None)]), serde_json::json!([]), "x");
        let shown = texts(&movie, false);
        assert_eq!(shown.iter().filter(|t| *t == "ALIST").count(), 2, "{shown:?}");
        assert!(!shown.iter().any(|t| t.contains(icons::SOURCES)));
    }
}

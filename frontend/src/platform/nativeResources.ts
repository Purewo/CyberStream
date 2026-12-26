// 播放启动用的资源读取与拍扁逻辑。这里不做任何跨播放缓存：每次点播放都重新
// 读一次当前登录会话有权看到的资源，结果只在这一次播放内使用。
import type { MovieResourceGroups, PlayOptions, Resource } from '../types';
import type { NativeResourceMeta, NativeSeasonMeta } from './nativePlayer';
import { episodeTitle, specialTitle } from '../episodeTitle';
import { movieService } from '../api/movie';
import { appendTicket } from '../api/playbackTicket';
import { resolveAssetUrl } from '../api/core';

type LoadGroups = (season?: number) => Promise<MovieResourceGroups | null>;

/**
 * 播放启动只读一次资源列表。已知目标在第几季时只取该季（外加无季资源），其余季
 * 由播放器切季时再取。按季结果不可用或不含目标资源时回退到全量，最多两次请求。
 */
export async function loadPlaybackGroups(load: LoadGroups, options: PlayOptions): Promise<MovieResourceGroups | null> {
  // 后端只接受正整数季号；特别篇（第 0 季）和未知季走全量。
  const season = Number.isInteger(options.season) && options.season! > 0 ? options.season : undefined;
  const usable = (groups: MovieResourceGroups | null) => !!groups?.items?.length
    && (!options.resourceId || groups.items.some(r => r.id === options.resourceId));
  const attempt = async (value?: number) => {
    try { return await load(value); } catch { return null; }
  };
  const first = await attempt(season);
  // 全量结果只要拿到了就用；目标资源不在其中时重取一遍也不会出现。
  if (usable(first) || (season === undefined && first)) return first;
  return await attempt() ?? first;
}

/** 后端分季索引 → 原生面板的季列表。没有任何条目的季标为未加载，切过去时再取。 */
export function toNativeSeasons(groups: MovieResourceGroups | null, requested?: number): NativeSeasonMeta[] {
  const items = new Set((groups?.items || []).map(r => r.id));
  return (groups?.groups?.seasons || []).flatMap(sg => {
    const present = (sg.resource_ids || []).filter(id => items.has(id));
    const loaded = present.length > 0 || sg.season === requested;
    const resourceIds = loaded ? present : (sg.resource_ids || []);
    if (resourceIds.length === 0) return [];
    return [{ season: sg.season, displayTitle: sg.display_title || `第 ${sg.season} 季`, resourceIds, loaded }];
  });
}

const extractEpisode = (r: Resource): string | undefined => {
  const info = (r as any).resource_info || {};
  let n: number | string | undefined =
    info?.display?.episode ?? r.episode;
  if (n != null && n !== '') return String(n);
  // 后端明确标了"电影正片"或 media_type_hint = movie 时直接返回 undefined。
  // filename 兜底正则会把 [106.24GB] 这种文件大小标签当成集号抠出来，
  // 导致单部电影被分成"正片 / 106"两个 tab（filename 里凡有方括号
  // 数字都会触发，包括 [www.xxx][1080p] 这类站点 / 画质标签）。
  const tech = info?.technical || {};
  const editCtx = info?.metadata?.edit_context || {};
  if (tech.flag_is_movie_feature || editCtx.media_type_hint === 'movie') {
    return undefined;
  }
  const fn: string = info?.file?.filename || r.filename || '';
  const reSxE = fn.match(/[Ss](\d+)[Ee](\d+)/);
  if (reSxE) return reSxE[2];
  const reSeasonEp = fn.match(/Season\s*\d+\s*Episode\s*(\d+)/i);
  if (reSeasonEp) return reSeasonEp[1];
  const reZh = fn.match(/第\s*(\d+)\s*[集话]/);
  if (reZh) return reZh[1];
  const reEp = fn.match(/(?:^|[^\w])(?:EP|Ep|ep|E|e)(?:\s*[-.]*\s*)?(\d+)/);
  if (reEp) return reEp[1];
  // 括号集号 (1) / （1）—— 国内站点常见命名 tang...S03 (1).mkv。
  // 放在裸数字兜底之前，半角全角都收。
  const reParen = fn.match(/[(（]\s*(\d{1,3})\s*[)）]/);
  if (reParen) return reParen[1];
  const reBare = fn.match(/(?:^|\s|-|\[)\s*(\d{1,3})(?:\s|-|\.|\]|$)/);
  if (reBare) return reBare[1];
  return undefined;
};

// 把每条 resource 拍扁成 NativeResourceMeta：附带直链、画质标签、
// 大小、画质 badge。badge 由 media_info / resource_info.technical
// 拼接 — 命中其中之一即填，避免空标签干扰视觉。
export function toNativeResource(r: Resource, ticket: string | null, isSeries: boolean): NativeResourceMeta {
  const tech = (r as any).resource_info?.technical || {};
  const info: any = (r as any).resource_info || {};
  // displayLabel 优先级和 web Player 行 1936 保持一致：
  //   resource_info.display.title → resource_info.file.filename → r.filename
  // r.display_label / r.filename 后端有时给空字符串，要 .filter(!empty)。
  const number = info.display?.episode ?? r.episode;
  const special = specialTitle(r, number, isSeries || r.season != null);
  const displayLabel: string | undefined =
    (info?.display?.title && String(info.display.title).trim()) ||
    (info?.file?.filename && String(info.file.filename).trim()) ||
    (r.display_label && String(r.display_label).trim()) ||
    (r.filename && String(r.filename).trim()) ||
    undefined;
  // storage_source.name → "bilibili" / "115 网盘" 这种 badge，渲染成
  // 大色块和源 badge 区分开（web 行 1931-1933）。
  const storageSource: string | undefined =
    info?.file?.storage_source?.name || undefined;
  // 文件大小：r.size_bytes 顶层 / resource_info.file.size_bytes 都可能填。
  const sizeBytes: number | undefined =
    r.size_bytes || info?.file?.size_bytes || undefined;
  const badges: string[] = [];
  const push = (v?: string | null) => {
    if (v && v.toUpperCase() !== 'UNKNOWN') badges.push(v);
  };
  push(tech.video_resolution_badge_label || r.media_info?.resolution);
  push(tech.video_dynamic_range_label);
  // 视频编码（HEVC/AVC）对用户决策无价值，原生播放器 badge 不再展示，
  // 与详情页顶部技术规格行保持一致。
  push(tech.audio_summary_label || tech.audio_codec_label || r.media_info?.audio_codec);
  push(tech.source_label);
  // 额外标签 (IMAX / Director's Cut 等)：详情页顶部规格行已展示；
  // 原生播放器右侧也补上，跟外面一致。
  if (Array.isArray(tech.extra_tags)) {
    tech.extra_tags.forEach((t: string) => push(t));
  }
  // 字幕：后端 resource_info.playback.subtitles 形态多变——
  //   - 老接口偶尔是 { items: [...] } 包裹
  //   - 新接口直接 array
  //   - 没字幕时可能是 null / undefined / {}
  // 统一拍成 array 再 map，否则 .map() 在对象上会 throw。
  const rawCandidate: any =
    info?.playback?.subtitles
    ?? (r as any).playback?.subtitles
    ?? (r as any).subtitles
    ?? [];
  const subtitlesRaw: any[] = Array.isArray(rawCandidate)
    ? rawCandidate
    : Array.isArray(rawCandidate?.items)
    ? rawCandidate.items
    : [];
  // mpv 在 native 进程里 sub-add 必须能直接 GET 到字幕文件，
  // 后端给的 url 形态有三种：
  //   - 相对路径 `/api/v1/...` 或 `/v1/...`：webview 自己拼 origin 没问题，
  //     丢给 Rust 后 mpv 不带 host 会拒，这里要拼成 `${apiBaseHost}/api/v1/...`
  //   - 绝对 URL 命中 /api/v1/... 路径：后端在反代后面时可能 scheme 错（实际
  //     对外 https，Flask 内部 http），URL 直接交给 mpv 会因 scheme 不一致
  //     连不上。这种情况只取 pathname+search，丢弃 origin，跟当前 apiBaseHost
  //     重新拼。仅本后端 /api/v1/ 路径处理；CDN / 外部 URL 原样返回。
  //   - 其他非 / 开头的奇怪输入：原样返回不动。
  // 注意走 getApiBase()，让用户在「系统配置 → 后端服务器」改的 URL 立即生效
  // （走 platform.getApiBase()，PC 端会读 localStorage 里的 cyber_pc_api_base）。
  const resolveSubUrl = (u: string): string => {
    return resolveAssetUrl(u) || '';
  };
  const subtitles = subtitlesRaw
    .map((s: any) => ({
      id: String(s.id ?? s.subtitle_id ?? ''),
      url: appendTicket(resolveSubUrl(String(s.url ?? s.stream_url ?? '')), ticket),
      label: s.label || s.match || s.filename || undefined,
      displayName: s.display_name || undefined,
      format: s.format || undefined,
      isDefault: !!s.is_default,
      language: typeof s.language === 'string'
        ? s.language : (s.language?.label || s.language?.name || s.language?.code || undefined),
      source: s.source || undefined,
      providerName: s.online?.provider_name || s.online?.provider_id || undefined,
      webPlayerSupported: s.web_player?.supported,
    }))
    .filter((s) => s.id && s.url);
  return {
    id: r.id,
    url: appendTicket(movieService.getStreamUrl(r.id), ticket),
    filename: r.filename,
    displayLabel,
    episodeTitle: number != null && String(number).trim() ? episodeTitle(r) : special,
    qualityLabel: r.quality_label,
    sizeBytes,
    storageSource,
    episode: special ? undefined : extractEpisode(r),
    season: r.season,
    badges,
    subtitles,
    // 清晰度档位由播放器在用户打开菜单时按需获取，启动时只标记是否支持。
    cloudTranscode: r.playback?.cloud_transcode?.supported === true,
  };
}

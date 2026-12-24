export interface ResolvedSeasonCardTitle {
  /** 父剧集主标题（如“剑来”） */
  title: string;
  /** 季信息副标题（如“第 2 季”、“特别篇”、“第 2 季 · 剑气长城”） */
  seasonLabel: string;
  /** 悬停提示与无障碍使用的完整标题（如“剑来 · 第 2 季”） */
  fullTitle: string;
}

const LEADING_SEP_RE = /^[\s:：\-—–·/|•,，]+/;
const TRAILING_SEP_RE = /[\s:：\-—–·/|•,，]+$/;

function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function getDefaultSeasonLabel(season: number): string {
  if (season === 0) return '特别篇';
  return `第 ${season} 季`;
}

function stripLeadingParentTitle(candidate: string, parentTitle: string): string {
  if (!candidate || !parentTitle) return candidate;
  const escaped = escapeRegExp(parentTitle);
  const re = new RegExp(`^${escaped}(?:$|(?=[\\s:：\\-—–·/|•(（第Ss]))`, 'i');
  if (!re.test(candidate)) return candidate;
  return candidate.slice(parentTitle.length).replace(LEADING_SEP_RE, '').trim();
}

function stripLeadingSeasonPrefix(text: string, season: number): { matched: boolean; rest: string } {
  if (!text) return { matched: false, rest: '' };
  if (season === 0) {
    const specialRe = /^(?:特别篇|特别季|番外篇|Specials?|SP(?:\s*0)?|Season\s*0|S00|S0|第\s*0\s*季)(?:$|[\s:：\-—–·/|•]+(.*))$/i;
    const m = text.match(specialRe);
    if (m) {
      return { matched: true, rest: (m[1] || '').replace(LEADING_SEP_RE, '').replace(TRAILING_SEP_RE, '').trim() };
    }
    return { matched: false, rest: text };
  }

  const s = String(season);
  const sPadded = s.padStart(2, '0');
  const seasonRe = new RegExp(
    `^(?:第\\s*0*${s}\\s*季|Season\\s*0*${s}|S(?:${sPadded}|${s}))(?:$|[\\s:：\\-—–·/|•]+(.*))$`,
    'i',
  );
  const m = text.match(seasonRe);
  if (m) {
    return { matched: true, rest: (m[1] || '').replace(LEADING_SEP_RE, '').replace(TRAILING_SEP_RE, '').trim() };
  }
  return { matched: false, rest: text };
}

/**
 * 规范化多季剧集分季卡片的主标题与季副标题：
 * - 保留父剧集名称为主标题，不让“第 2 季”等季文案覆盖剧名；
 * - 清晰展示“第 N 季”或“特别篇”；
 * - 保留有意义的自定义季副标题（如“游郭篇”、“剑气长城”），并避免剧名与季号重复。
 */
export function resolveSeasonCardTitles(
  parentTitle: string | null | undefined,
  season: number,
  rawDisplayTitle?: string | null,
  rawSeasonTitle?: string | null,
): ResolvedSeasonCardTitle {
  const safeParent = (parentTitle || '').trim() || 'Unknown Title';
  const defaultSeason = getDefaultSeasonLabel(season);

  const rawCandidate = (rawDisplayTitle || '').trim() || (rawSeasonTitle || '').trim();
  const strippedParent = stripLeadingParentTitle(rawCandidate, safeParent);

  let seasonLabel = defaultSeason;
  if (strippedParent) {
    const { matched, rest } = stripLeadingSeasonPrefix(strippedParent, season);
    if (matched) {
      seasonLabel = rest ? `${defaultSeason} · ${rest}` : defaultSeason;
    } else if (season === 0 && /(?:特别篇|special|ova|sp)/i.test(strippedParent)) {
      seasonLabel = strippedParent;
    } else {
      seasonLabel = `${defaultSeason} · ${strippedParent}`;
    }
  }

  return {
    title: safeParent,
    seasonLabel,
    fullTitle: `${safeParent} · ${seasonLabel}`,
  };
}

export function formatCardFullTitle(title: string, seasonLabel?: string | null): string {
  const cleanTitle = (title || '').trim();
  const cleanSeason = (seasonLabel || '').trim();
  if (!cleanSeason) return cleanTitle;
  return cleanTitle ? `${cleanTitle} · ${cleanSeason}` : cleanSeason;
}

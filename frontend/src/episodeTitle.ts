// The API also synthesizes display.title for untitled resources.
export function episodeTitle(resource: {
  resource_info?: { display?: { title?: string | null; episode_label?: string | null; has_manual_metadata?: boolean }; file?: { filename?: string } };
  filename?: string;
}) {
  const display = resource.resource_info?.display;
  const title = display?.title?.trim();
  if (!display?.has_manual_metadata || !title || title === display.episode_label?.trim()
      || title === resource.resource_info?.file?.filename || title === resource.filename) return undefined;
  return title;
}

export function specialTitle(resource: Parameters<typeof episodeTitle>[0], episode: unknown, series: boolean) {
  if (!series || String(episode ?? '').trim()) return undefined;
  return episodeTitle(resource);
}

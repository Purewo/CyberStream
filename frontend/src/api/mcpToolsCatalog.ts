export type McpToolAccess = 'user' | 'personal' | 'account' | 'admin';

export type McpToolCategoryId =
  | 'catalog'
  | 'libraries'
  | 'user_data'
  | 'playback'
  | 'metadata'
  | 'storage'
  | 'system';

export interface McpToolCategoryMeta {
  id: McpToolCategoryId;
  label: string;
}

export interface McpToolCatalogItem {
  name: string;
  category: McpToolCategoryId;
  access: McpToolAccess;
  readOnly: boolean;
  requiresVault?: boolean;
  descriptionZh: string;
}

export const MCP_TOOL_CATEGORIES: McpToolCategoryMeta[] = [
  { id: 'catalog', label: '片库浏览与推荐' },
  { id: 'libraries', label: '专辑管理与扫描' },
  { id: 'user_data', label: '历史、收藏与成就' },
  { id: 'playback', label: '播放与字幕' },
  { id: 'metadata', label: '元数据与审查修复' },
  { id: 'storage', label: '存储挂载与资源治理' },
  { id: 'system', label: '后台任务与系统审计' },
];

export const MCP_TOOL_ACCESS_META: Record<
  McpToolAccess,
  { label: string; badgeClass: string; hint: string }
> = {
  user: {
    label: '全员可用',
    badgeClass: 'bg-cyan-500/15 text-cyan-300 border-cyan-500/30',
    hint: '已登录用户及管理员均可调用，受片库可见性规则约束',
  },
  personal: {
    label: '个人数据',
    badgeClass: 'bg-emerald-500/15 text-emerald-300 border-emerald-500/30',
    hint: '作用于当前账号或本地单用户数据，收藏类工具需额外私密库授权',
  },
  account: {
    label: '多用户账号',
    badgeClass: 'bg-purple-500/15 text-purple-300 border-purple-500/30',
    hint: '仅多用户模式启用账号可用，并校验存储源归属',
  },
  admin: {
    label: '仅管理员',
    badgeClass: 'bg-amber-500/15 text-amber-300 border-amber-500/30',
    hint: '仅管理员或单用户本地模式可调用',
  },
};

/**
 * 与后端 backend/app/services/mcp_tools.py 保持一一对应的 个暴露工具目录。
 */
export const MCP_TOOLS_CATALOG: McpToolCatalogItem[] = [
  // 片库浏览与推荐 (10)
  { name: 'movies_search', category: 'catalog', access: 'user', readOnly: true, descriptionZh: '按关键词、类型、地区、年份、排序与分页搜索和浏览片库影视' },
  { name: 'movie_detail', category: 'catalog', access: 'user', readOnly: true, descriptionZh: '获取单部影视的完整详情与元数据信息' },
  { name: 'movie_resources', category: 'catalog', access: 'user', readOnly: true, descriptionZh: '查询影视关联的分组播放资源列表与规格' },
  { name: 'movie_seasons', category: 'catalog', access: 'user', readOnly: true, descriptionZh: '查询剧集的季列表与分集信息' },
  { name: 'movie_recommendations', category: 'catalog', access: 'user', readOnly: true, descriptionZh: '获取与指定影视相关的相似推荐列表' },
  { name: 'catalog_recommendations', category: 'catalog', access: 'user', readOnly: true, descriptionZh: '基于当前账号可见片库获取个性化推荐' },
  { name: 'catalog_featured', category: 'catalog', access: 'user', readOnly: true, descriptionZh: '获取片库精选轮播与推荐影视' },
  { name: 'catalog_filters', category: 'catalog', access: 'user', readOnly: true, descriptionZh: '获取片库可用的分类、地区、年份等筛选项字典' },
  { name: 'homepage', category: 'catalog', access: 'user', readOnly: true, descriptionZh: '获取个性化主页及各个内容分区数据' },
  { name: 'other_videos', category: 'catalog', access: 'admin', readOnly: true, descriptionZh: '浏览公开片库之外的其他视频文件' },

  // 专辑管理与扫描 (17)
  { name: 'libraries_list', category: 'libraries', access: 'user', readOnly: true, descriptionZh: '列出当前账号可见的全部媒体专辑' },
  { name: 'library_detail', category: 'libraries', access: 'user', readOnly: true, descriptionZh: '获取指定专辑的详细配置与统计' },
  { name: 'library_movies', category: 'libraries', access: 'user', readOnly: true, descriptionZh: '浏览指定专辑下的影视列表' },
  { name: 'library_featured', category: 'libraries', access: 'user', readOnly: true, descriptionZh: '获取指定专辑的精选影视' },
  { name: 'library_recommendations', category: 'libraries', access: 'user', readOnly: true, descriptionZh: '获取指定专辑内的推荐影视' },
  { name: 'library_filters', category: 'libraries', access: 'user', readOnly: true, descriptionZh: '获取指定专辑的可用筛选条件' },
  { name: 'library_create', category: 'libraries', access: 'admin', readOnly: false, descriptionZh: '创建新的媒体专辑' },
  { name: 'library_update', category: 'libraries', access: 'admin', readOnly: false, descriptionZh: '更新专辑名称、图标或展示配置' },
  { name: 'library_delete', category: 'libraries', access: 'admin', readOnly: false, descriptionZh: '删除指定媒体专辑' },
  { name: 'library_sources', category: 'libraries', access: 'admin', readOnly: true, descriptionZh: '列出专辑绑定的存储源目录列表' },
  { name: 'library_source_add', category: 'libraries', access: 'admin', readOnly: false, descriptionZh: '为专辑新增存储源目录绑定' },
  { name: 'library_source_update', category: 'libraries', access: 'admin', readOnly: false, descriptionZh: '修改专辑已绑定的存储源目录规则' },
  { name: 'library_source_delete', category: 'libraries', access: 'admin', readOnly: false, descriptionZh: '移除专辑的指定存储源目录绑定' },
  { name: 'library_memberships', category: 'libraries', access: 'admin', readOnly: true, descriptionZh: '查询专辑的显式包含/排除影视成员列表' },
  { name: 'library_memberships_set', category: 'libraries', access: 'admin', readOnly: false, descriptionZh: '设置专辑的显式包含或排除影视成员' },
  { name: 'library_memberships_remove', category: 'libraries', access: 'admin', readOnly: false, descriptionZh: '移除专辑的显式影视成员规则' },
  { name: 'library_scan', category: 'libraries', access: 'admin', readOnly: false, descriptionZh: '触发指定专辑的媒体目录扫描任务' },

  // 历史、收藏与成就 (15)
  { name: 'favorites_library', category: 'user_data', access: 'personal', readOnly: true, requiresVault: true, descriptionZh: '获取个人虚拟收藏专辑信息（需私密库授权）' },
  { name: 'favorites_library_movies', category: 'user_data', access: 'personal', readOnly: true, requiresVault: true, descriptionZh: '浏览个人虚拟收藏专辑内的影视（需私密库授权）' },
  { name: 'favorites_library_featured', category: 'user_data', access: 'personal', readOnly: true, requiresVault: true, descriptionZh: '获取个人收藏专辑精选影视（需私密库授权）' },
  { name: 'favorites_library_recommendations', category: 'user_data', access: 'personal', readOnly: true, requiresVault: true, descriptionZh: '基于个人收藏获取推荐影视（需私密库授权）' },
  { name: 'favorites_library_filters', category: 'user_data', access: 'personal', readOnly: true, requiresVault: true, descriptionZh: '获取个人收藏专辑的筛选条件（需私密库授权）' },
  { name: 'history_list', category: 'user_data', access: 'personal', readOnly: true, descriptionZh: '查询个人观看历史与播放进度记录' },
  { name: 'history_report', category: 'user_data', access: 'personal', readOnly: false, descriptionZh: '上报并保存个人观看进度' },
  { name: 'history_delete', category: 'user_data', access: 'personal', readOnly: false, descriptionZh: '删除单条个人观看历史记录' },
  { name: 'history_clear', category: 'user_data', access: 'personal', readOnly: false, descriptionZh: '清空当前账号/本地范围的全部观看历史' },
  { name: 'favorites_list', category: 'user_data', access: 'personal', readOnly: true, requiresVault: true, descriptionZh: '列出个人收藏影视列表（需私密库授权）' },
  { name: 'favorite_get', category: 'user_data', access: 'personal', readOnly: true, requiresVault: true, descriptionZh: '查询指定影视是否已加入个人收藏（需私密库授权）' },
  { name: 'favorite_add', category: 'user_data', access: 'personal', readOnly: false, requiresVault: true, descriptionZh: '将指定影视添加到个人收藏（需私密库授权）' },
  { name: 'favorite_remove', category: 'user_data', access: 'personal', readOnly: false, requiresVault: true, descriptionZh: '将指定影视移出个人收藏（需私密库授权）' },
  { name: 'achievements_list', category: 'user_data', access: 'personal', readOnly: true, descriptionZh: '查看个人成就奖章与解锁进度' },
  { name: 'achievement_unlock', category: 'user_data', access: 'personal', readOnly: false, descriptionZh: '解锁支持的行为类个人成就' },

  // 播放与字幕 (10)
  { name: 'playback_info', category: 'playback', access: 'user', readOnly: true, descriptionZh: '获取资源的外部/标准播放清单与媒体信息' },
  { name: 'playback_qualities', category: 'playback', access: 'user', readOnly: true, descriptionZh: '列出资源可用的转码/直放清晰度选项' },
  { name: 'subtitle_settings', category: 'playback', access: 'user', readOnly: true, descriptionZh: '读取资源当前生效的字幕偏好与偏移设置' },
  { name: 'subtitle_settings_update', category: 'playback', access: 'user', readOnly: false, descriptionZh: '更新当前用户/范围对指定资源的字幕设置' },
  { name: 'subtitles_online_search', category: 'playback', access: 'user', readOnly: true, descriptionZh: '按资源信息搜索在线外挂字幕候选' },
  { name: 'subtitles_online_preview', category: 'playback', access: 'user', readOnly: true, descriptionZh: '下载在线字幕候选并预览解码后的字幕文本' },
  { name: 'subtitles_online_bind', category: 'playback', access: 'admin', readOnly: false, descriptionZh: '下载并绑定在线字幕到共享资源' },
  { name: 'subtitles_upload', category: 'playback', access: 'admin', readOnly: false, descriptionZh: '上传文本或 Base64 本地字幕并绑定到共享资源' },
  { name: 'subtitle_set_default', category: 'playback', access: 'admin', readOnly: false, descriptionZh: '将指定字幕设为共享资源的默认字幕' },
  { name: 'subtitle_delete', category: 'playback', access: 'admin', readOnly: false, descriptionZh: '删除共享资源已绑定的指定字幕' },

  // 元数据与审查修复 (30)
  { name: 'metadata_overview', category: 'metadata', access: 'admin', readOnly: true, descriptionZh: '查看全库元数据覆盖率与刮削概览' },
  { name: 'metadata_quality_summary', category: 'metadata', access: 'admin', readOnly: true, descriptionZh: '汇总元数据质量分布与待复核队列统计' },
  { name: 'metadata_review_taxonomy', category: 'metadata', access: 'admin', readOnly: true, descriptionZh: '获取元数据审查问题分类字典' },
  { name: 'metadata_providers', category: 'metadata', access: 'admin', readOnly: true, descriptionZh: '查看已启用的元数据提供方与能力' },
  { name: 'metadata_work_items', category: 'metadata', access: 'admin', readOnly: true, descriptionZh: '列出待人工处理的元数据工作项队列' },
  { name: 'metadata_episode_review', category: 'metadata', access: 'admin', readOnly: true, descriptionZh: '列出待审查的分集元数据问题项' },
  { name: 'metadata_episode_diagnostics', category: 'metadata', access: 'admin', readOnly: true, descriptionZh: '诊断指定剧集的分集命名与元数据匹配状态' },
  { name: 'metadata_pending_publish', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '批量发布已审查通过的待审批影视条目' },
  { name: 'metadata_pending_backfill', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '为匹配条件的条目回填待审查状态' },
  { name: 'metadata_search', category: 'metadata', access: 'admin', readOnly: true, descriptionZh: '在元数据源中搜索指定影视的匹配候选' },
  { name: 'metadata_preview', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '预览应用某个元数据候选后的字段变更' },
  { name: 'metadata_match', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '将影视绑定匹配到选定的元数据候选' },
  { name: 'metadata_refresh', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '刷新已匹配影视的最新元数据信息' },
  { name: 'metadata_rescrape', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '重新刮削单部影视的元数据与海报' },
  { name: 'metadata_rescrape_batch', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '同步批量重新刮削多部影视元数据' },
  { name: 'metadata_rescrape_plan', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '预览批量重刮削计划与影响范围' },
  { name: 'metadata_rescrape_job', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '启动后台批量重刮削任务' },
  { name: 'movie_create_manual', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '手动创建一条影视元数据记录' },
  { name: 'movie_edit', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '手动编辑影视标题、简介、年份等元数据' },
  { name: 'movie_visibility', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '调整影视在公开片库中的可见性状态' },
  { name: 'movie_resources_sync', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '同步并重算指定影视关联的资源信息' },
  { name: 'movie_resources_attach', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '将未归属或错配的资源重新挂载到指定影视' },
  { name: 'resources_delete', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '按资源 ID 单条或批量移除索引，保留影片和源文件' },
  { name: 'resources_path_migrate', category: 'storage', access: 'user', readOnly: false, descriptionZh: '迁移单条资源的存储路径或存储源（支持 dry_run 预览，需授予资源路径迁移权限）' },
  { name: 'resources_path_prefix_migrate', category: 'storage', access: 'user', readOnly: false, descriptionZh: '按目录前缀批量迁移资源路径或存储源（默认预览，dry_run=false 执行，需授予资源路径迁移权限）' },
  { name: 'resource_metadata_edit', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '编辑单个视频资源的季集号与分集元数据' },
  { name: 'resources_metadata_edit', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '批量编辑一部影视下多个资源的分集元数据' },
  { name: 'season_metadata_edit', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '编辑剧集指定季的标题、简介与海报信息' },
  { name: 'images_status', category: 'metadata', access: 'admin', readOnly: true, descriptionZh: '查看影视海报与背景图的本地缓存状态' },
  { name: 'images_preload', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '预加载并缓存影视海报与剧照图片资产' },
  { name: 'images_refresh', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '强制刷新影视本地图片资产缓存' },
  { name: 'image_delete', category: 'metadata', access: 'admin', readOnly: false, descriptionZh: '删除指定影视的特定类型缓存图片' },
  { name: 'resource_reviews', category: 'metadata', access: 'admin', readOnly: true, descriptionZh: '查询待处理的资源异常审查队列' },

  // 存储挂载与资源治理 (16)
  { name: 'storage_sources', category: 'storage', access: 'admin', readOnly: true, descriptionZh: '列出全部已配置的存储挂载点（自动脱敏凭据）' },
  { name: 'storage_source', category: 'storage', access: 'admin', readOnly: true, descriptionZh: '获取单个存储挂载点的详细状态与配置' },
  { name: 'storage_health', category: 'storage', access: 'admin', readOnly: true, descriptionZh: '检测指定存储挂载点的实时连通性与健康度' },
  { name: 'storage_browse', category: 'storage', access: 'admin', readOnly: true, descriptionZh: '浏览指定存储挂载点下的远端或本地目录' },
  { name: 'storage_refresh', category: 'storage', access: 'admin', readOnly: false, descriptionZh: '刷新存储挂载点的授权会话或目录缓存' },
  { name: 'storage_scan', category: 'storage', access: 'admin', readOnly: false, descriptionZh: '启动指定存储挂载点的增量/全量媒体扫描' },
  { name: 'storage_provider_types', category: 'storage', access: 'admin', readOnly: true, descriptionZh: '查询系统支持的存储协议与网盘类型列表' },
  { name: 'storage_capabilities', category: 'storage', access: 'admin', readOnly: true, descriptionZh: '获取各类存储驱动的能力矩阵说明' },
  { name: 'storage_offline_download', category: 'storage', access: 'account', readOnly: false, descriptionZh: '向当前账号归属的云盘挂载点提交磁力离线下载' },
  { name: 'resource_governance_summary', category: 'storage', access: 'admin', readOnly: true, descriptionZh: '汇总片库资源失效、重复与治理状态' },
  { name: 'resource_governance_items', category: 'storage', access: 'admin', readOnly: true, descriptionZh: '列出可治理的异常或冗余资源条目' },
  { name: 'resource_governance_plan', category: 'storage', access: 'admin', readOnly: false, descriptionZh: '预览资源清理/治理计划及影响范围' },
  { name: 'resource_governance_job', category: 'storage', access: 'admin', readOnly: false, descriptionZh: '启动后台资源治理清理任务' },
  { name: 'resource_governance_live_check', category: 'storage', access: 'admin', readOnly: false, descriptionZh: '启动资源在线存活批量巡检任务' },
  { name: 'resource_governance_restore_plan', category: 'storage', access: 'admin', readOnly: false, descriptionZh: '预览已归档/清理资源的恢复计划' },
  { name: 'resource_governance_restore_job', category: 'storage', access: 'admin', readOnly: false, descriptionZh: '启动后台资源恢复任务' },

  // 后台任务与系统审计 (14)
  { name: 'system_health', category: 'system', access: 'user', readOnly: true, descriptionZh: '检查 CyberStream 后端服务与数据库健康状态' },
  { name: 'system_scan_status', category: 'system', access: 'admin', readOnly: true, descriptionZh: '查询当前全局媒体扫描进度与状态' },
  { name: 'system_scan', category: 'system', access: 'admin', readOnly: false, descriptionZh: '触发全局媒体库扫描任务' },
  { name: 'jobs_list', category: 'system', access: 'admin', readOnly: true, descriptionZh: '列出系统后台异步任务队列与历史' },
  { name: 'job_detail', category: 'system', access: 'admin', readOnly: true, descriptionZh: '查看单个后台任务的详细日志与结果' },
  { name: 'jobs_prune', category: 'system', access: 'admin', readOnly: false, descriptionZh: '按保留策略清理已完成的后台历史任务' },
  { name: 'tmdb_config_status', category: 'system', access: 'admin', readOnly: true, descriptionZh: '查看脱敏后的 TMDB 凭据与代理配置状态' },
  { name: 'tmdb_check', category: 'system', access: 'admin', readOnly: true, descriptionZh: '测试 TMDB 接口连通性与令牌有效性' },
  { name: 'homepage_config', category: 'system', access: 'admin', readOnly: true, descriptionZh: '读取全站主页布局与分区配置' },
  { name: 'homepage_config_update', category: 'system', access: 'admin', readOnly: false, descriptionZh: '更新全站主页布局与分区配置' },
  { name: 'users_list', category: 'system', access: 'admin', readOnly: true, descriptionZh: '列出多用户账号及其片库可见性规则' },
  { name: 'user_detail', category: 'system', access: 'admin', readOnly: true, descriptionZh: '查询单个账号的详细信息与片库规则' },
  { name: 'user_visibility', category: 'system', access: 'admin', readOnly: true, descriptionZh: '预览指定账号实际可访问的专辑与影视范围' },
  { name: 'audit_list', category: 'system', access: 'admin', readOnly: true, descriptionZh: '查询系统安全操作与 MCP 审计日志' },
];

export interface McpToolVisibilityContext {
  isAdmin: boolean;
  mode: 'account' | 'local';
}

/**
 * 与后端 backend/app/services/mcp_tools.py 中的 can_call(tool, principal) 保持一致：
 * - account: 仅多用户模式已认证账号 (mode === 'account')
 * - personal: 多用户模式已认证账号，或单用户本地模式 (两者均满足)
 * - user: 所有已认证用户或本地模式
 * - admin: 仅管理员或单用户本地模式
 */
export function canAccessMcpTool(
  tool: McpToolCatalogItem,
  ctx: McpToolVisibilityContext,
): boolean {
  if (tool.access === 'account') {
    return ctx.mode === 'account';
  }
  if (tool.access === 'personal') {
    return true;
  }
  if (tool.access === 'user') {
    return true;
  }
  return ctx.isAdmin || ctx.mode === 'local';
}

export function getAccessibleMcpTools(ctx: McpToolVisibilityContext): McpToolCatalogItem[] {
  return MCP_TOOLS_CATALOG.filter((tool) => canAccessMcpTool(tool, ctx));
}

/**
 * 与后端 backend/app/services/mcp_tools.py 中 SCOPE_TOOLS 保持一致。
 * 未在此表中的工具不对个人密钥开放（仅共享管理员 API 凭证可调用）。
 */
export const MCP_SCOPE_TOOL_NAMES: Record<string, readonly string[]> = {
  catalog_read: [
    'movies_search', 'movies_missing_episodes', 'movie_detail', 'movie_resources', 'movie_seasons',
    'movie_recommendations', 'catalog_recommendations', 'catalog_featured', 'catalog_filters', 'homepage',
    'libraries_list', 'library_detail', 'library_movies', 'library_featured', 'library_recommendations',
    'library_filters', 'playback_info', 'playback_qualities',
  ],
  history_sync: ['history_list', 'history_report', 'history_delete', 'history_clear'],
  subtitle_access: [
    'subtitle_settings', 'subtitle_settings_update', 'subtitles_online_search', 'subtitles_online_preview',
  ],
  private_favorites: [
    'favorites_library', 'favorites_library_movies', 'favorites_library_featured',
    'favorites_library_recommendations', 'favorites_library_filters', 'favorites_list',
    'favorite_get', 'favorite_add', 'favorite_remove',
  ],
  library_manage: [
    'library_memberships', 'library_memberships_set', 'library_memberships_remove',
    'library_scan', 'storage_scan', 'system_scan_status', 'system_scan',
    'subtitles_online_bind', 'subtitles_upload', 'subtitle_set_default', 'subtitle_delete',
    'metadata_overview', 'metadata_quality_summary', 'metadata_review_taxonomy', 'metadata_providers',
    'metadata_work_items', 'metadata_episode_review', 'metadata_episode_diagnostics', 'metadata_pending_publish',
    'metadata_pending_backfill', 'metadata_search', 'metadata_preview', 'metadata_match', 'metadata_refresh',
    'metadata_rescrape', 'metadata_rescrape_batch', 'metadata_rescrape_plan', 'metadata_rescrape_job',
    'movie_create_manual', 'movie_edit', 'movie_visibility', 'movie_resources_sync', 'movie_resources_attach',
    'resources_delete', 'resource_metadata_edit', 'resources_metadata_edit', 'season_metadata_edit',
  ],
  user_manage: ['users_list', 'user_detail', 'user_visibility', 'user_library_rules_update'],
  resource_cleanup: ['resources_delete'],
  resource_path_migrate: ['resources_path_migrate', 'resources_path_prefix_migrate'],
};

const TOOL_REQUIRED_SCOPES = new Map<string, string[]>();
for (const [scope, names] of Object.entries(MCP_SCOPE_TOOL_NAMES)) {
  for (const name of names) {
    const list = TOOL_REQUIRED_SCOPES.get(name) ?? [];
    list.push(scope);
    TOOL_REQUIRED_SCOPES.set(name, list);
  }
}

export type McpToolGrantStatus = 'granted' | 'not_granted' | 'shared_admin_only';

export function getMcpToolGrantStatus(
  toolName: string,
  grantedScopes: Iterable<string> | null | undefined,
): McpToolGrantStatus {
  const required = TOOL_REQUIRED_SCOPES.get(toolName);
  if (!required || required.length === 0) {
    return 'shared_admin_only';
  }
  const granted = new Set(grantedScopes ?? []);
  return required.some((scope) => granted.has(scope)) ? 'granted' : 'not_granted';
}

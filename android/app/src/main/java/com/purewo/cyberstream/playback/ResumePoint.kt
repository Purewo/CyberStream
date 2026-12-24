package com.purewo.cyberstream.playback

import com.purewo.cyberstream.data.HistoryItem
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.ResourceCatalog
import com.purewo.cyberstream.data.SeasonGroup
import com.purewo.cyberstream.data.UserData

data class ResumePoint(val resource: Resource, val data: UserData)

/** 剧集只认当前季的记录，避免把其他季的进度显示到本季。 */
fun resolveResume(
    catalog: ResourceCatalog,
    group: SeasonGroup?,
    movie: Movie,
    history: List<HistoryItem>,
): ResumePoint? {
    val series = catalog.seasons.isNotEmpty()
    if (series && group == null) return null
    val ids = group?.resourceIds?.toSet() ?: catalog.resources.mapTo(HashSet()) { it.id }
    // 播放结束后会先刷新历史，因此历史记录比资源接口附带的进度更新。
    val latest = history.firstOrNull { it.resourceId in ids }?.let { it.data.copy(resourceId = it.resourceId) }
        ?: (group?.userData ?: movie.userData.takeIf { !series })
    if (latest == null || !latest.resumable || latest.resourceId !in ids) return null
    val resource = catalog.resource(latest.resourceId) ?: return null
    val season = latest.season ?: resource.season
    if (group != null && season != null && season != group.season) return null
    return ResumePoint(resource, latest)
}

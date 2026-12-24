"""Compare the visible catalog with the published episode schedule."""

import logging
import re
from collections import defaultdict
from datetime import date, datetime, timedelta, timezone

from flask import current_app
from sqlalchemy import func, or_
from sqlalchemy.exc import SQLAlchemyError

from backend.app.api.library_helpers import apply_public_movie_visibility_filter
from backend.app.db.database import scanner_adapter
from backend.app.extensions import db
from backend.app.models import MediaResource, Movie, MovieSeasonMetadata
from backend.app.services.resource_visibility import personal_resource_filter
from backend.app.services.tmdb import _parse_tmdb_date, scraper
from backend.app.services.user_access import apply_current_user_movie_visibility_filter


logger = logging.getLogger(__name__)
REFRESH_MODES = ("auto", "true", "false")
_TMDB_TV_ID = re.compile(r"tv/[0-9]+")
_TERMINAL_STATUSES = {"ended": "ended", "canceled": "canceled", "cancelled": "canceled"}
_ONGOING_STATUSES = {"returning series", "in production", "planned", "pilot"}


def _series_status(movie):
    raw = (movie.series_status or "").strip().lower()
    if raw in _TERMINAL_STATUSES:
        return _TERMINAL_STATUSES[raw]
    if movie.in_production is True or raw in _ONGOING_STATUSES:
        return "ongoing"
    return "unknown"


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


def _refresh_airing_metadata(movie, mode, today):
    timestamp = movie.airing_metadata_refreshed_at
    result = {
        "status": "skipped",
        "refreshed_at": timestamp.isoformat() + "Z" if timestamp else None,
        "warning": None,
    }
    tmdb_id = movie.tmdb_id or ""
    if mode == "false" or not _TMDB_TV_ID.fullmatch(tmdb_id):
        return result
    if mode == "auto":
        if _series_status(movie) in _TERMINAL_STATUSES.values():
            return result
        ttl = timedelta(seconds=current_app.config.get("MISSING_EPISODES_REFRESH_TTL_SECONDS", 21600))
        if timestamp and _utcnow() - timestamp < ttl:
            return {**result, "status": "cached"}

    movie_id = movie.id
    try:
        metadata = scraper.get_tv_airing_metadata(tmdb_id, today)
    except Exception:
        logger.exception("Episode schedule lookup failed for movie %s", movie_id)
        metadata = None
    if metadata is None:
        return {**result, "status": "failed", "warning": "TMDB schedule unavailable. Using local metadata."}

    try:
        db.session.refresh(movie)
        if movie.tmdb_id != tmdb_id or movie.airing_metadata_refreshed_at != timestamp:
            return {**result, "status": "skipped", "warning": "Movie metadata changed during refresh."}
        scanner_adapter.sync_movie_series_metadata(movie, metadata)
        scanner_adapter.sync_movie_season_metadata(movie, metadata["season_metadata"], schedule_only=True)
        refreshed_at = _utcnow()
        movie.airing_metadata_refreshed_at = refreshed_at
        db.session.commit()
    except SQLAlchemyError:
        db.session.rollback()
        logger.exception("Episode schedule could not be saved for movie %s", movie_id)
        return {**result, "status": "failed", "warning": "Could not save the schedule. Using local metadata."}
    return {"status": "refreshed", "refreshed_at": refreshed_at.isoformat() + "Z", "warning": None}


def _aired_numbers(metadata, next_episode, season, today):
    if metadata is None:
        return None
    air_date = _parse_tmdb_date(metadata.air_date)
    if air_date and air_date > today:
        return set()
    total = metadata.episode_count
    if total == 0:
        return set()
    if isinstance(metadata.episode_air_dates, dict):
        return {
            int(number) for number, raw_date in metadata.episode_air_dates.items()
            if number.isdecimal() and int(number) > 0 and (total is None or int(number) <= total)
            and (airing := _parse_tmdb_date(raw_date)) and airing <= today
        }

    count = metadata.aired_episode_count
    if count is None and air_date:
        count = 1
    if next_episode and next_episode.get("season_number") == season:
        next_date = _parse_tmdb_date(next_episode.get("air_date"))
        next_number = next_episode.get("episode_number")
        if next_date and next_date > today and type(next_number) is int and next_number > 0:
            if next_number == 1:
                count = 0
            elif count is not None:
                count = min(count, next_number - 1)
    if count is None:
        return None
    return set(range(1, 1 + max(0, min(count, total) if total is not None else count)))


def _season_result(season, metadata, available, next_episode, today):
    total = metadata.episode_count if metadata else None
    aired = _aired_numbers(metadata, next_episode, season, today)
    aired_count = len(aired) if aired is not None else None
    missing = sorted(aired - available) if aired is not None else []
    return {
        "season": season,
        "air_date": metadata.air_date if metadata else None,
        "total_episodes": total,
        "aired_episodes": aired_count,
        "unaired_episodes": total - aired_count if total is not None and aired_count is not None else None,
        "available_count": len(available),
        "available_episode_numbers": sorted(available),
        "missing_count": len(missing),
        "missing_episode_numbers": missing,
        "missing_episode_codes": [f"S{season:02d}E{number:02d}" for number in missing],
        "has_missing": bool(missing),
        "is_complete": aired is not None and not missing,
    }


def scan_missing_episodes(*, movie_id=None, only_missing=False, refresh="auto", include_specials=False, today=None):
    today = today or date.today()
    tmdb_id = func.lower(Movie.tmdb_id)
    query = apply_current_user_movie_visibility_filter(apply_public_movie_visibility_filter(Movie.query))
    query = query.filter(or_(
        tmdb_id.like("tv/%"), tmdb_id.like("bangumi/%"), tmdb_id.like("loc-tv-%"),
        func.upper(Movie.scraper_source) == Movie.MANUAL_SOURCE_TV,
        Movie.season_metadata.any(),
        Movie.resources.any(personal_resource_filter() & or_(MediaResource.season.isnot(None), MediaResource.episode > 0)),
    ))
    if movie_id:
        query = query.filter(Movie.id == movie_id)
    movies = query.order_by(Movie.title, Movie.id).all()
    if movie_id and not movies:
        return None
    refresh_results = {movie.id: _refresh_airing_metadata(movie, refresh, today) for movie in movies}

    available = defaultdict(lambda: defaultdict(set))
    metadata_by_movie = defaultdict(dict)
    movie_ids = list(refresh_results)
    first_season = 0 if include_specials else 1
    for offset in range(0, len(movie_ids), 500):
        batch = movie_ids[offset:offset + 500]
        resource_rows = db.session.query(MediaResource.movie_id, MediaResource.season, MediaResource.episode)
        resource_rows = resource_rows.filter(
            MediaResource.movie_id.in_(batch),
            or_(MediaResource.season >= first_season, MediaResource.season.is_(None) & (MediaResource.episode > 0)),
        ).distinct()
        for related_id, season, episode in resource_rows:
            if season is None and episode is not None and episode > 0:
                season = 1
            if season is not None and season >= first_season:
                numbers = available[related_id][season]
                if episode is not None and episode > 0:
                    numbers.add(episode)
        metadata_rows = MovieSeasonMetadata.query.filter(
            MovieSeasonMetadata.movie_id.in_(batch), MovieSeasonMetadata.season >= first_season,
        )
        for metadata in metadata_rows:
            metadata_by_movie[metadata.movie_id][metadata.season] = metadata

    items = []
    for movie in movies:
        movie_metadata = metadata_by_movie[movie.id]
        movie_available = available[movie.id]
        next_episode = movie.next_episode_to_air
        seasons = [
            _season_result(season, movie_metadata.get(season), movie_available[season], next_episode, today)
            for season in sorted(movie_metadata.keys() | movie_available.keys())
        ]
        count = sum(season["missing_count"] for season in seasons)
        status = _series_status(movie)
        items.append({
            "movie_id": movie.id,
            "title": movie.title,
            "original_title": movie.original_title,
            "year": movie.year,
            "tmdb_id": movie.tmdb_id,
            "is_ongoing": status == "ongoing",
            "series_status": status,
            "raw_series_status": movie.series_status,
            "has_missing": bool(count),
            "is_complete": bool(seasons) and all(season["is_complete"] for season in seasons),
            "missing_count": count,
            "next_episode_to_air": next_episode,
            "metadata_refresh": refresh_results[movie.id],
            "seasons": seasons,
        })

    matched = [item for item in items if item["has_missing"]]
    returned = matched if only_missing and not movie_id else items
    return {
        "as_of_date": today.isoformat(),
        "scope": "movie" if movie_id else "library",
        "refresh_mode": refresh,
        "summary": {
            "scanned_count": len(items),
            "returned_count": len(returned),
            "series_with_missing": len(matched),
            "missing_count": sum(item["missing_count"] for item in matched),
            "refresh_failed_count": sum(item["metadata_refresh"]["status"] == "failed" for item in items),
        },
        "items": returned,
    }

from datetime import date, datetime, timedelta
from uuid import uuid4

import pytest
from sqlalchemy import create_engine, inspect

from backend.app.db.schema import ensure_sqlite_schema
from backend.app.extensions import db
from backend.app.models import Library, LibrarySource, MediaResource, Movie, MovieSeasonMetadata, StorageSource, UserLibraryRule
from backend.app.services import missing_episodes
from backend.app.services.tmdb import TMDBScraper
from tests.test_mcp_service import call, issue, make_app, open_session, rpc, session_client


SCAN = "/api/v1/movies/missing-episodes"
TODAY = date(2026, 12, 20)


@pytest.fixture(autouse=True)
def freeze_calendar(monkeypatch):
    class Calendar(date):
        @classmethod
        def today(cls):
            return TODAY

    monkeypatch.setattr(missing_episodes, "date", Calendar)


@pytest.fixture
def app():
    return make_app(USER_MANAGEMENT_ENABLED=False, AUTH_ENABLED=False)


def add_series(tmdb_id, *, source_id=None, resources=(), seasons=(), **fields):
    movie = Movie(tmdb_id=tmdb_id, title=tmdb_id, cover="/poster.jpg", scraper_source="TMDB", **fields)
    db.session.add(movie)
    db.session.flush()
    for index, (season, episode) in enumerate(resources):
        db.session.add(MediaResource(
            movie_id=movie.id, source_id=source_id, season=season, episode=episode, path=f"{tmdb_id}/{index}.mkv",
        ))
    for season in seasons:
        db.session.add(MovieSeasonMetadata(movie_id=movie.id, **season))
    db.session.commit()
    return movie.id


def read_scan(client, path=SCAN, **args):
    response = client.get(path, query_string=args)
    assert response.status_code == 200, response.get_json()
    return response.get_json()["data"]


def test_library_and_single_series_scan(app):
    with app.app_context():
        missing_id = add_series(
            "tv/123", series_status="Returning Series", in_production=True,
            next_episode_to_air={"season_number": 2, "episode_number": 3, "air_date": "2026-12-21", "name": "Next"},
            resources=[(1, 1), (1, 1), (1, 2)],
            seasons=[
                {"season": 0, "episode_count": 1, "aired_episode_count": 1},
                {"season": 1, "episode_count": 2, "aired_episode_count": 2},
                {"season": 2, "episode_count": 4, "episode_air_dates": {
                    "1": "2026-12-19", "2": "2026-12-20", "3": "2026-12-21", "4": None,
                }},
                {"season": 3, "air_date": "2027-01-01", "episode_count": 5, "aired_episode_count": 5},
            ],
        )
        complete_id = add_series("bangumi/2", series_status="Ended", resources=[(1, 1)], seasons=[
            {"season": 1, "episode_count": 1, "aired_episode_count": 1},
        ])
        local_id = add_series("loc-tv-manual", resources=[(None, 1)])
        hidden_id = add_series("tv/9", catalog_visibility_status=Movie.CATALOG_VISIBILITY_HIDDEN)
        film_id = add_series("movie/123")

    client = app.test_client()
    scan = read_scan(client, refresh="false")
    assert scan["as_of_date"] == TODAY.isoformat()
    assert scan["scope"] == "library"
    assert scan["summary"] == {
        "scanned_count": 3, "returned_count": 3, "series_with_missing": 1, "missing_count": 2, "refresh_failed_count": 0,
    }
    by_id = {item["movie_id"]: item for item in scan["items"]}
    assert set(by_id) == {missing_id, complete_id, local_id}
    item = by_id[missing_id]
    assert item["is_ongoing"] and item["series_status"] == "ongoing"
    assert item["raw_series_status"] == "Returning Series"
    assert item["next_episode_to_air"]["episode_number"] == 3
    season1, season2, season3 = item["seasons"]
    assert season1["available_count"] == 2
    assert season1["available_episode_numbers"] == [1, 2]
    assert season1["is_complete"]
    assert (season2["total_episodes"], season2["aired_episodes"], season2["unaired_episodes"]) == (4, 2, 2)
    assert season2["available_episode_numbers"] == []
    assert season2["missing_episode_numbers"] == [1, 2]
    assert season2["missing_episode_codes"] == ["S02E01", "S02E02"]
    assert season3["aired_episodes"] == 0 and season3["missing_count"] == 0
    assert by_id[local_id]["seasons"][0]["aired_episodes"] is None
    assert by_id[local_id]["seasons"][0]["available_episode_numbers"] == [1]
    assert not by_id[local_id]["is_complete"]
    assert by_id[complete_id]["series_status"] == "ended" and not by_id[complete_id]["is_ongoing"]

    filtered = read_scan(client, refresh="false", only_missing="true", include_specials="true")
    assert len(filtered["items"]) == 1
    assert filtered["items"][0]["seasons"][0]["missing_episode_codes"] == ["S00E01"]
    args = {"refresh": "false", "only_missing": "true"}
    single = read_scan(client, movie_id=complete_id, **args)
    assert single["scope"] == "movie"
    assert single["items"][0]["is_complete"] and not single["items"][0]["has_missing"]
    assert single == read_scan(client, f"/api/v1/movies/{complete_id}/missing-episodes", **args)

    for movie_id in (film_id, hidden_id, str(uuid4())):
        assert client.get(SCAN, query_string={"movie_id": movie_id}).status_code == 404
    for args in ({"movie_id": "no"}, {"refresh": "yes"}, {"only_missing": "maybe"}, {"include_specials": "2"}):
        assert client.get(SCAN, query_string=args).status_code == 400


def test_refresh_modes_converge_on_cached_metadata_and_handle_failures(app, monkeypatch):
    with app.app_context():
        ongoing_id = add_series("tv/11", series_status="Returning Series", resources=[(1, 1)])
        unknown_id = add_series("tv/12")
        ended_id = add_series("tv/13", series_status="Ended")
        add_series("bangumi/14")

    calls = []

    def online(tmdb_id, today):
        calls.append((tmdb_id, today))
        if tmdb_id == "tv/12":
            raise TimeoutError("private upstream details")
        return {
            "series_status": "Returning Series",
            "in_production": True,
            "next_episode_to_air": None,
            "season_metadata": [
                {"season": 2, "air_date": "2026-12-20", "episode_count": 4, "aired_episode_count": 1,
                 "episode_air_dates": {"1": "2026-12-20", "3": "2026-12-21"}},
            ],
        }

    monkeypatch.setattr(missing_episodes.scraper, "get_tv_airing_metadata", online)
    client = app.test_client()
    read_scan(client, refresh="false")
    assert calls == []
    first = read_scan(client)
    assert calls == [("tv/11", TODAY), ("tv/12", TODAY)]
    by_id = {item["movie_id"]: item for item in first["items"]}
    assert by_id[ongoing_id]["metadata_refresh"]["status"] == "refreshed"
    assert by_id[ongoing_id]["seasons"][1]["missing_episode_codes"] == ["S02E01"]
    assert by_id[unknown_id]["metadata_refresh"]["status"] == "failed"
    assert "private upstream details" not in by_id[unknown_id]["metadata_refresh"]["warning"]
    assert by_id[ended_id]["metadata_refresh"]["status"] == "skipped"
    assert first["summary"]["refresh_failed_count"] == 1

    cached = read_scan(client, movie_id=ongoing_id)["items"][0]
    assert cached["metadata_refresh"]["status"] == "cached"
    assert len(calls) == 2
    with app.app_context():
        movie = db.session.get(Movie, ongoing_id)
        assert movie.in_production is True
        season = db.session.get(MovieSeasonMetadata, (ongoing_id, 2))
        assert season.aired_episode_count == 1
        movie.airing_metadata_refreshed_at = datetime(2000, 1, 1)
        db.session.commit()
    assert read_scan(client, movie_id=ongoing_id)["items"][0]["metadata_refresh"]["status"] == "refreshed"
    assert read_scan(client, movie_id=ended_id, refresh="true")["items"][0]["metadata_refresh"]["status"] == "refreshed"

    monkeypatch.setattr(missing_episodes.scraper, "get_tv_airing_metadata", lambda *args: None)
    fallback = read_scan(client, movie_id=ongoing_id, refresh="true")["items"][0]
    assert fallback["metadata_refresh"]["status"] == "failed"
    assert fallback["seasons"][1]["missing_episode_codes"] == ["S02E01"]
    with app.app_context():
        report = missing_episodes.scan_missing_episodes(
            movie_id=ongoing_id, refresh="false", today=TODAY + timedelta(days=1),
        )
    assert report["items"][0]["seasons"][1]["missing_episode_numbers"] == [1, 3]


def test_tmdb_refresh_uses_episode_dates_and_skips_future_season_lookup(monkeypatch):
    scraper = TMDBScraper()
    requested = []

    def get(url, *args, **kwargs):
        requested.append(url)
        if url.endswith("/tv/20"):
            return {
                "status": "Returning Series", "in_production": True,
                "seasons": [
                    {"season_number": 1, "episode_count": 4, "air_date": "2026-12-18"},
                    {"season_number": 2, "episode_count": 5, "air_date": "2027-01-01"},
                ],
                "next_episode_to_air": {"season_number": 1, "episode_number": 2, "air_date": "2026-12-21"},
            }
        assert url.endswith("/season/1")
        return {"episodes": [
            {"episode_number": 1, "air_date": "2026-12-18"},
            {"episode_number": 2, "air_date": "2026-12-21"},
            {"episode_number": 3, "air_date": "2026-12-20"},
            {"episode_number": 4, "air_date": None},
        ]}

    monkeypatch.setattr(scraper, "_get", get)
    data = scraper.get_tv_airing_metadata("tv/20", TODAY)
    first, future = data["season_metadata"]
    assert first["aired_episode_count"] == 2
    assert first["episode_air_dates"]["2"] == "2026-12-21"
    assert future["aired_episode_count"] == 0
    assert len(requested) == 2
    assert data["next_episode_to_air"]["episode_number"] == 2


def test_scans_follow_account_visibility_via_rest_and_mcp():
    app = make_app(MCP_ENABLED=True)
    viewer, user_id = session_client(app, "viewer")
    with app.app_context():
        source = StorageSource(name="source", type="local", config={"root_path": "."})
        library = Library(name="Allowed", slug="allowed")
        db.session.add_all([source, library])
        db.session.flush()
        db.session.add_all([
            LibrarySource(library_id=library.id, source_id=source.id, root_path="tv/21"),
            UserLibraryRule(user_id=user_id, library_id=library.id, mode="allow"),
        ])
        allowed = add_series("tv/21", source_id=source.id, resources=[(1, 1)])
        denied = add_series("tv/22", source_id=source.id, resources=[(1, 1)])

    assert app.test_client().get(SCAN).status_code == 401
    assert viewer.get(SCAN, query_string={"movie_id": denied, "refresh": "false"}).status_code == 403
    assert viewer.get(f"/api/v1/movies/{denied}/missing-episodes").status_code == 403
    report = read_scan(viewer, refresh="false")
    assert [item["movie_id"] for item in report["items"]] == [allowed]
    headers = open_session(app.test_client(), issue(viewer))
    tools = rpc(viewer, "tools/list", headers=headers).json["result"]["tools"]
    tool = next(tool for tool in tools if tool["name"] == "movies_missing_episodes")
    params = tool["inputSchema"]["properties"]["query"]["properties"]
    assert set(params) == {"movie_id", "only_missing", "refresh", "include_specials"}
    assert params["movie_id"]["format"] == "uuid"
    assert params["refresh"]["enum"] == ["auto", "true", "false"]
    assert call(viewer, headers, "movies_missing_episodes", {"query": {"refresh": "false"}})["structuredContent"]["data"] == report
    result = call(viewer, headers, "movies_missing_episodes", {"query": {"movie_id": allowed, "refresh": "false"}})
    assert not result["isError"] and result["structuredContent"]["data"]["scope"] == "movie"
    denied_result = call(viewer, headers, "movies_missing_episodes", {"query": {"movie_id": denied, "refresh": "false"}})
    assert denied_result["isError"] and denied_result["structuredContent"]["code"] == 40320


def test_sqlite_airing_fields_migrate_idempotently():
    engine = create_engine("sqlite://")
    with engine.begin() as conn:
        conn.exec_driver_sql("CREATE TABLE movies (id VARCHAR(36) PRIMARY KEY)")
        conn.exec_driver_sql("INSERT INTO movies (id) VALUES ('existing')")
        conn.exec_driver_sql("CREATE TABLE movie_season_metadata (movie_id VARCHAR(36), season INTEGER)")
    ensure_sqlite_schema(engine)
    ensure_sqlite_schema(engine)
    inspector = inspect(engine)
    assert {col["name"] for col in inspector.get_columns("movies")} >= {
        "series_status", "in_production", "next_episode_to_air", "airing_metadata_refreshed_at",
    }
    assert "episode_air_dates" in {col["name"] for col in inspector.get_columns("movie_season_metadata")}
    with engine.connect() as conn:
        assert conn.exec_driver_sql("SELECT series_status, in_production FROM movies").one() == (None, None)

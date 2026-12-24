from __future__ import annotations

import sys
import unittest
from unittest.mock import patch

from tests.path_cleaner_test_utils import PROJECT_ROOT

if str(PROJECT_ROOT) not in sys.path:
    sys.path.insert(0, str(PROJECT_ROOT))

from backend.app import create_app
from backend.app.extensions import db
from backend.app.models import MediaResource, Movie, MovieSeasonMetadata


class TVSeasonPosterTests(unittest.TestCase):
    def setUp(self):
        self.app = create_app({
            "TESTING": True,
            "SQLALCHEMY_DATABASE_URI": "sqlite:///:memory:",
        })
        self.ctx = self.app.app_context()
        self.ctx.push()
        db.drop_all()
        db.create_all()
        self.client = self.app.test_client()

    def tearDown(self):
        db.session.remove()
        db.drop_all()
        self.ctx.pop()

    def test_movie_simple_dict_includes_season_cards(self):
        movie = Movie(
            tmdb_id="tv/100",
            title="赛博番剧",
            original_title="Cyber Anime",
            year=2024,
            cover="https://image.tmdb.org/t/p/w500/series-poster.jpg",
            scraper_source="TMDB",
        )
        db.session.add(movie)
        db.session.commit()

        db.session.add_all([
            MovieSeasonMetadata(
                movie_id=movie.id,
                season=1,
                title="第一季",
                overview="season one",
                air_date="2024-01-01",
                poster="https://image.tmdb.org/t/p/w500/season-1.jpg",
                episode_count=12,
            ),
            MovieSeasonMetadata(
                movie_id=movie.id,
                season=2,
                title="第二季",
                overview="season two",
                air_date="2025-01-01",
                poster="https://image.tmdb.org/t/p/w500/season-2.jpg",
                episode_count=12,
            ),
        ])
        db.session.add_all([
            MediaResource(movie_id=movie.id, path="anime/s1e01.mkv", filename="s1e01.mkv", season=1, episode=1),
            MediaResource(movie_id=movie.id, path="anime/s2e01.mkv", filename="s2e01.mkv", season=2, episode=1),
        ])
        db.session.commit()

        payload = movie.to_simple_dict()

        self.assertEqual(2, payload["season_count"])
        self.assertTrue(payload["has_multi_season_content"])
        self.assertEqual(2, len(payload["season_cards"]))
        self.assertEqual(1, payload["season_cards"][0]["season"])
        self.assertEqual("https://image.tmdb.org/t/p/w500/season-1.jpg", payload["season_cards"][0]["poster_url"])
        self.assertTrue(payload["season_cards"][0]["has_distinct_poster"])
        for card in payload["season_cards"]:
            season = card["season"]
            self.assertEqual(f"/api/v1/movies/{movie.id}/seasons/{season}/images/poster", card["poster_asset_url"])
            self.assertEqual([f"https://image.tmdb.org/t/p/w500/season-{season}.jpg"], card["poster_asset_fallback_urls"])
        self.assertEqual(12, payload["season_cards"][0]["episode_count"])
        self.assertEqual(1, payload["season_cards"][0]["available_episode_count"])

    def test_season_cards_reuse_series_asset_for_missing_or_identical_poster(self):
        movie = Movie(
            tmdb_id="tv/shared-poster",
            title="Shared poster",
            cover="https://image.tmdb.org/t/p/w500/shared.jpg",
        )
        db.session.add(movie)
        db.session.flush()
        db.session.add_all([
            MovieSeasonMetadata(movie_id=movie.id, season=2, poster=movie.cover),
            MediaResource(movie_id=movie.id, path="show/s1e01.mkv", filename="s1e01.mkv", season=1, episode=1),
            MediaResource(movie_id=movie.id, path="show/s2e01.mkv", filename="s2e01.mkv", season=2, episode=1),
        ])
        db.session.commit()
        self.app.config["IMAGE_ASSET_PUBLIC_BASE_URL"] = "https://assets.example.test"

        payload = movie.to_simple_dict()

        self.assertEqual(["movie_fallback", "season"], [card["poster_source"] for card in payload["season_cards"]])
        for card in payload["season_cards"]:
            self.assertEqual(movie.cover, card["poster_url"])
            self.assertFalse(card["has_distinct_poster"])
            self.assertEqual(payload["poster_asset_url"], card["poster_asset_url"])
            self.assertEqual(payload["poster_asset_fallback_urls"], card["poster_asset_fallback_urls"])

    def test_match_syncs_season_metadata_and_seasons_endpoint_returns_posters(self):
        movie = Movie(
            tmdb_id="tv/old",
            title="旧番剧",
            original_title="Old Anime",
            year=2023,
            cover="https://image.tmdb.org/t/p/w500/old-series.jpg",
            scraper_source="LOCAL_FALLBACK",
        )
        db.session.add(movie)
        db.session.commit()

        db.session.add_all([
            MediaResource(movie_id=movie.id, path="anime/s1e01.mkv", filename="s1e01.mkv", season=1, episode=1),
            MediaResource(movie_id=movie.id, path="anime/s2e01.mkv", filename="s2e01.mkv", season=2, episode=1),
            MovieSeasonMetadata(
                movie_id=movie.id,
                season=3,
                title="旧第三季",
                poster="https://image.tmdb.org/t/p/w500/stale.jpg",
            ),
        ])
        db.session.commit()

        tmdb_payload = {
            "tmdb_id": "tv/67954",
            "title": "新番剧",
            "original_title": "New Anime",
            "year": 2024,
            "rating": 8.8,
            "description": "test",
            "cover": "https://image.tmdb.org/t/p/w500/series-new.jpg",
            "background_cover": "https://image.tmdb.org/t/p/original/backdrop.jpg",
            "category": ["动画"],
            "director": "Creator",
            "actors": ["甲"],
            "country": "JP",
            "scraper_source": "TMDB",
            "series_status": "Returning Series",
            "in_production": True,
            "next_episode_to_air": {"season_number": 2, "episode_number": 2, "air_date": "2025-01-08", "name": None},
            "season_metadata": [
                {
                    "season": 1,
                    "title": "第一季",
                    "overview": "season one",
                    "air_date": "2024-01-01",
                    "poster": "https://image.tmdb.org/t/p/w500/season-1.jpg",
                    "episode_count": 12,
                },
                {
                    "season": 2,
                    "title": "第二季",
                    "overview": "season two",
                    "air_date": "2025-01-01",
                    "poster": "https://image.tmdb.org/t/p/w500/season-2.jpg",
                    "episode_count": 12,
                },
            ],
        }

        with patch("backend.app.api.library_routes.scraper.get_movie_details", return_value=tmdb_payload):
            response = self.client.post(
                f"/api/v1/movies/{movie.id}/metadata/match",
                json={
                    "tmdb_id": "tv/67954",
                    "media_type_hint": "tv",
                    "apply": True,
                },
            )

        self.assertEqual(200, response.status_code)
        refreshed = db.session.get(Movie, movie.id)
        seasons = MovieSeasonMetadata.query.filter_by(movie_id=movie.id).order_by(MovieSeasonMetadata.season.asc()).all()
        self.assertEqual("tv/67954", refreshed.tmdb_id)
        self.assertEqual("Returning Series", refreshed.series_status)
        self.assertTrue(refreshed.in_production)
        self.assertEqual(tmdb_payload["next_episode_to_air"], refreshed.next_episode_to_air)
        self.assertEqual([1, 2], [item.season for item in seasons])
        self.assertEqual("https://image.tmdb.org/t/p/w500/season-1.jpg", seasons[0].poster)

        detail_payload = response.get_json()["data"]
        self.assertNotIn("resources", detail_payload)
        self.assertEqual(2, len(detail_payload["season_cards"]))
        self.assertEqual("https://image.tmdb.org/t/p/w500/season-2.jpg", detail_payload["season_cards"][1]["poster_url"])

        resources_response = self.client.get(f"/api/v1/movies/{movie.id}/resources")
        self.assertEqual(200, resources_response.status_code)
        resources_payload = resources_response.get_json()["data"]
        self.assertEqual(2, len(resources_payload["items"]))
        self.assertNotIn("standalone_items", resources_payload)
        self.assertNotIn("season_groups", resources_payload)
        self.assertEqual([], resources_payload["groups"]["standalone"]["resource_ids"])
        self.assertEqual([1, 2], [item["season"] for item in resources_payload["groups"]["seasons"]])
        self.assertEqual(1, resources_payload["groups"]["seasons"][0]["episode_count"])
        self.assertNotIn("items", resources_payload["groups"]["seasons"][0])

        seasons_response = self.client.get(f"/api/v1/movies/{movie.id}/seasons")
        self.assertEqual(200, seasons_response.status_code)
        seasons_payload = seasons_response.get_json()["data"]
        self.assertEqual(2, len(seasons_payload["items"]))
        self.assertEqual("https://image.tmdb.org/t/p/w500/season-1.jpg", seasons_payload["items"][0]["poster_url"])
        self.assertEqual(
            f"/api/v1/movies/{movie.id}/seasons/1/images/poster",
            seasons_payload["items"][0]["poster_asset_url"],
        )
        self.assertEqual(
            ["https://image.tmdb.org/t/p/w500/season-1.jpg"],
            seasons_payload["items"][0]["poster_asset_fallback_urls"],
        )
        self.assertEqual(2, seasons_payload["summary"]["season_metadata_count"])
        self.assertEqual("needs_attention", seasons_payload["summary"]["episode_diagnostics"]["status"])
        self.assertEqual([1, 2], seasons_payload["summary"]["episode_diagnostics"]["seasons_needing_attention"])

    def test_movie_resources_can_hydrate_single_season(self):
        movie = Movie(
            tmdb_id="tv/resources-season-filter",
            title="多季番剧",
            original_title="Multi Season",
            year=2026,
            cover="https://image.tmdb.org/t/p/w500/series.jpg",
            scraper_source="TMDB",
        )
        db.session.add(movie)
        db.session.commit()

        season_1_resource = MediaResource(
            movie_id=movie.id,
            path="anime/S01E01.mkv",
            filename="S01E01.mkv",
            season=1,
            episode=1,
        )
        season_2_resource = MediaResource(
            movie_id=movie.id,
            path="anime/S02E01.mkv",
            filename="S02E01.mkv",
            season=2,
            episode=1,
        )
        standalone_resource = MediaResource(
            movie_id=movie.id,
            path="anime/special.mkv",
            filename="special.mkv",
        )
        db.session.add_all([
            season_1_resource,
            season_2_resource,
            standalone_resource,
        ])
        db.session.commit()

        response = self.client.get(f"/api/v1/movies/{movie.id}/resources?season=1")

        self.assertEqual(200, response.status_code)
        payload = response.get_json()["data"]
        item_ids = {item["id"] for item in payload["items"]}
        self.assertEqual({season_1_resource.id, standalone_resource.id}, item_ids)
        self.assertEqual([1, 2], [item["season"] for item in payload["groups"]["seasons"]])
        self.assertEqual([season_2_resource.id], payload["groups"]["seasons"][1]["resource_ids"])
        self.assertEqual([standalone_resource.id], payload["groups"]["standalone"]["resource_ids"])
        self.assertEqual(3, payload["summary"]["total_items"])
        self.assertEqual(2, payload["summary"]["hydrated_item_count"])
        self.assertEqual(1, payload["summary"]["selected_season"])
        self.assertEqual(3, payload["summary"]["playback_source_count"])
        self.assertEqual(2, payload["summary"]["hydrated_playback_source_count"])
        playback_resource_ids = {
            resource_id
            for group in payload["groups"]["playback_sources"]
            for resource_id in group["resource_ids"]
        }
        self.assertEqual({season_1_resource.id, standalone_resource.id}, playback_resource_ids)

    def test_movie_resources_reject_invalid_season_filter(self):
        movie = Movie(
            tmdb_id="tv/resources-season-filter-invalid",
            title="多季番剧",
            original_title="Multi Season",
            year=2026,
        )
        db.session.add(movie)
        db.session.commit()

        response = self.client.get(f"/api/v1/movies/{movie.id}/resources?season=abc")

        self.assertEqual(400, response.status_code)
        self.assertEqual(40019, response.get_json()["code"])

    def test_seasons_endpoint_reports_episode_diagnostics(self):
        movie = Movie(
            tmdb_id="tv/diagnostics",
            title="缺集番剧",
            original_title="Episode Diagnostics",
            year=2026,
            cover="https://image.tmdb.org/t/p/w500/series.jpg",
            scraper_source="TMDB",
        )
        db.session.add(movie)
        db.session.commit()

        db.session.add(MovieSeasonMetadata(movie_id=movie.id, season=1, title="第一季", episode_count=5))
        db.session.add_all([
            MediaResource(movie_id=movie.id, path="anime/S01E01.mkv", filename="S01E01.mkv", season=1, episode=1),
            MediaResource(movie_id=movie.id, path="anime/S01E03.mkv", filename="S01E03.mkv", season=1, episode=3),
            MediaResource(movie_id=movie.id, path="anime/S01E03.1080p.mkv", filename="S01E03.1080p.mkv", season=1, episode=3),
            MediaResource(movie_id=movie.id, path="anime/S01-special.mkv", filename="S01-special.mkv", season=1),
        ])
        db.session.commit()

        response = self.client.get(f"/api/v1/movies/{movie.id}/seasons")

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        season = data["items"][0]
        diagnostics = season["episode_diagnostics"]

        self.assertEqual("needs_attention", diagnostics["status"])
        self.assertEqual("incomplete", diagnostics["coverage_status"])
        self.assertEqual(5, diagnostics["expected_episode_count"])
        self.assertEqual("metadata", diagnostics["expected_source"])
        self.assertEqual([1, 3], diagnostics["available_episode_numbers"])
        self.assertEqual([2, 4, 5], diagnostics["missing_episode_numbers"])
        self.assertEqual([3], diagnostics["duplicate_episode_numbers"])
        self.assertEqual(1, len(diagnostics["unnumbered_resource_ids"]))
        self.assertEqual(
            {
                "episode_count_mismatch",
                "episode_number_missing",
                "duplicate_episode_numbers",
                "missing_episode_numbers",
            },
            set(diagnostics["issue_codes"]),
        )
        self.assertEqual("needs_attention", data["summary"]["episode_diagnostics"]["status"])
        self.assertEqual([1], data["summary"]["episode_diagnostics"]["seasons_needing_attention"])

    def test_complete_episode_alternates_do_not_require_review(self):
        movie = Movie(
            tmdb_id="tv/episode-alternates",
            title="多版本番剧",
            original_title="Episode Alternates",
            year=2026,
            cover="https://image.tmdb.org/t/p/w500/series.jpg",
            scraper_source="TMDB",
        )
        db.session.add(movie)
        db.session.commit()

        db.session.add(MovieSeasonMetadata(movie_id=movie.id, season=1, title="第一季", episode_count=2))
        db.session.add_all([
            MediaResource(movie_id=movie.id, path="anime/S01E01.AMZN.mkv", filename="S01E01.AMZN.mkv", season=1, episode=1),
            MediaResource(movie_id=movie.id, path="anime/S01E01.NOW.mkv", filename="S01E01.NOW.mkv", season=1, episode=1),
            MediaResource(movie_id=movie.id, path="anime/S01E02.AMZN.mkv", filename="S01E02.AMZN.mkv", season=1, episode=2),
            MediaResource(movie_id=movie.id, path="anime/S01E02.NOW.mkv", filename="S01E02.NOW.mkv", season=1, episode=2),
        ])
        db.session.commit()

        response = self.client.get(f"/api/v1/movies/{movie.id}/seasons")

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        diagnostics = data["items"][0]["episode_diagnostics"]

        self.assertEqual("ok", diagnostics["status"])
        self.assertEqual("complete", diagnostics["coverage_status"])
        self.assertEqual([], diagnostics["issue_codes"])
        self.assertEqual([], diagnostics["duplicate_episode_numbers"])
        self.assertEqual([1, 2], diagnostics["alternate_episode_numbers"])
        self.assertEqual("complete", data["summary"]["episode_diagnostics"]["coverage_status"])

    def test_future_episodes_do_not_require_review_until_aired(self):
        movie = Movie(
            tmdb_id="tv/future-episode",
            title="未来集番剧",
            original_title="Future Episode",
            year=2026,
            cover="https://image.tmdb.org/t/p/w500/series.jpg",
            scraper_source="TMDB",
        )
        db.session.add(movie)
        db.session.commit()

        db.session.add(MovieSeasonMetadata(
            movie_id=movie.id,
            season=1,
            title="第一季",
            episode_count=41,
            aired_episode_count=40,
        ))
        db.session.add_all([
            MediaResource(
                movie_id=movie.id,
                path=f"anime/S01E{episode:02d}.mkv",
                filename=f"S01E{episode:02d}.mkv",
                season=1,
                episode=episode,
            )
            for episode in range(1, 41)
        ])
        db.session.commit()

        response = self.client.get(f"/api/v1/movies/{movie.id}/seasons")

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        season = data["items"][0]
        diagnostics = season["episode_diagnostics"]

        self.assertEqual(41, season["tmdb_episode_count"])
        self.assertEqual(40, season["aired_episode_count"])
        self.assertEqual("ok", diagnostics["status"])
        self.assertEqual("complete", diagnostics["coverage_status"])
        self.assertEqual(40, diagnostics["expected_episode_count"])
        self.assertEqual([], diagnostics["missing_episode_numbers"])
        self.assertEqual("ok", data["summary"]["episode_diagnostics"]["status"])

    def test_episode_diagnostics_endpoint_returns_dry_run_repair_plan(self):
        movie = Movie(
            tmdb_id="tv/repair-plan",
            title="修复建议番剧",
            original_title="Episode Repair Plan",
            year=2026,
            cover="https://image.tmdb.org/t/p/w500/series.jpg",
            scraper_source="TMDB",
        )
        db.session.add(movie)
        db.session.commit()

        db.session.add(MovieSeasonMetadata(movie_id=movie.id, season=1, title="第一季", episode_count=3))
        first = MediaResource(movie_id=movie.id, path="anime/S01E01.mkv", filename="S01E01.mkv", season=1, episode=1)
        missing_slot = MediaResource(movie_id=movie.id, path="anime/S01E02.mkv", filename="S01E02.mkv", season=1)
        occupied_slot = MediaResource(movie_id=movie.id, path="anime/S01E03.mkv", filename="S01E03.mkv", season=1)
        duplicate_a = MediaResource(movie_id=movie.id, path="anime/S01E03.1080p.mkv", filename="S01E03.1080p.mkv", season=1, episode=3)
        duplicate_b = MediaResource(movie_id=movie.id, path="anime/S01E03.2160p.mkv", filename="S01E03.2160p.mkv", season=1, episode=3)
        db.session.add_all([first, missing_slot, occupied_slot, duplicate_a, duplicate_b])
        db.session.commit()

        response = self.client.get(f"/api/v1/movies/{movie.id}/episode-diagnostics")

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertTrue(data["dry_run"])
        self.assertEqual(f"/api/v1/movies/{movie.id}/resources/metadata", data["apply_endpoint"])
        self.assertEqual(
            [{"id": missing_slot.id, "season": 1, "episode": 2}],
            data["apply_payload"]["items"],
        )
        self.assertEqual(1, len(data["seasons"]))
        suggestion_types = {item["type"] for item in data["seasons"][0]["suggestions"]}
        self.assertIn("update_resource_episode", suggestion_types)
        self.assertIn("manual_review", suggestion_types)
        self.assertIn("review_duplicate_episode", suggestion_types)
        self.assertEqual(["parsed_episode_already_occupied"], [item["code"] for item in data["warnings"]])
        self.assertEqual("needs_attention", data["summary"]["status"])


if __name__ == "__main__":
    unittest.main()

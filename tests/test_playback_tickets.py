from __future__ import annotations

import sys
import unittest
from unittest.mock import Mock, patch

from tests.path_cleaner_test_utils import PROJECT_ROOT

if str(PROJECT_ROOT) not in sys.path:
    sys.path.insert(0, str(PROJECT_ROOT))

from backend.app import create_app
from backend.app.extensions import db
from backend.app.models import History, Library, LibrarySource, MediaResource, Movie, StorageSource, User, UserLibraryRule
from backend.app.services.audio_transcode import (
    AudioTranscodeOptions,
    AudioTranscodeStream,
    get_audio_transcode_profile,
    reset_audio_transcode_runtime_state_for_tests,
)
from backend.app.services.login_rate_limit import clear_all_login_failures
from backend.app.services.users import set_user_password


class PlaybackTicketTests(unittest.TestCase):
    def create_app(self, **overrides):
        clear_all_login_failures()
        config = {
            "TESTING": True,
            "SQLALCHEMY_DATABASE_URI": "sqlite:///:memory:",
            "USER_MANAGEMENT_ENABLED": True,
            "SESSION_SECRET": "test-session-secret",
            "SECRET_KEY": "test-session-secret",
            "PLAYBACK_TICKET_TTL_SECONDS": 43200,
            "API_TOKEN": "",
            "AUTH_ENABLED": False,
        }
        config.update(overrides)
        app = create_app(config)
        ctx = app.app_context()
        ctx.push()
        self.addCleanup(lambda: self._cleanup(ctx))
        return app

    def _cleanup(self, ctx):
        clear_all_login_failures()
        db.session.remove()
        db.drop_all()
        ctx.pop()

    def _create_user_and_resource(self):
        user = User(username="viewer", display_name="Viewer", role=User.ROLE_USER, is_enabled=True)
        set_user_password(user, "password-123")
        source = StorageSource(name="Local", type="local", config={"root_path": "/tmp"})
        movie = Movie(
            tmdb_id="playback-ticket-movie",
            title="Playback Ticket",
            original_title="Playback Ticket",
            cover="https://img.example/ticket.jpg",
            scraper_source="TMDB",
        )
        db.session.add_all([user, source, movie])
        db.session.flush()
        resource = MediaResource(
            movie_id=movie.id,
            source_id=source.id,
            path="ticket.mp4",
            filename="ticket.mp4",
            label="Movie",
        )
        library = Library(name="Shared", slug="shared")
        db.session.add_all([resource, library])
        db.session.flush()
        db.session.add_all([LibrarySource(library_id=library.id, source_id=source.id, root_path="/"),
                            UserLibraryRule(user_id=user.id, library_id=library.id, mode="allow")])
        db.session.commit()
        return user, resource

    def _issue_user_ticket(self, app):
        _user, resource = self._create_user_and_resource()
        client = app.test_client()
        login = client.post(
            "/api/v1/auth/login",
            json={"username": "viewer", "password": "password-123"},
        )
        self.assertEqual(200, login.status_code)
        issued = client.post("/api/v1/auth/playback-ticket")
        self.assertEqual(200, issued.status_code, issued.get_data(as_text=True))
        data = issued.get_json()["data"]
        self.assertEqual(43200, data["ttl"])
        self.assertTrue(data["ticket"])
        return resource, data

    def test_playback_ticket_rechecks_object_grant_before_using_provider(self):
        app = self.create_app()
        resource, data = self._issue_user_ticket(app)
        movie_id = resource.movie_id
        other_source = StorageSource(name="Other copy", type="webdav", config={})
        db.session.add(other_source)
        db.session.flush()
        private_copy = MediaResource(
            movie_id=movie_id, source_id=other_source.id, path="private.mp4",
            filename="private.mp4", label="Private",
        )
        db.session.add(private_copy)
        db.session.commit()

        client = app.test_client()
        params = {"ticket": data["ticket"]}
        allowed_stream = f"/api/v1/resources/{resource.id}/stream"
        denied_base = f"/api/v1/resources/{private_copy.id}"
        provider = Mock()
        provider.get_stream_data.return_value = (iter([b"data"]), 206, 4, "bytes 0-3/16")
        with patch("backend.app.api.player_routes.provider_factory.get_provider", return_value=provider) as resolve:
            response = client.get(allowed_stream, query_string=params, headers={"Range": "bytes=0-3"})
            self.assertEqual(206, response.status_code)
            self.assertEqual(b"data", response.data)
            self.assertIn("no-store", response.headers["Cache-Control"])
            provider.get_stream_data.assert_called_once_with("ticket.mp4", "bytes=0-3")

            for path in (
                "/stream",
                "/streaming-qualities",
                "/stream-transcoded",
                "/audio-transcode",
                "/subtitles/online/search",
            ):
                with self.subTest(path=path):
                    self.assertEqual(403, client.get(denied_base + path, query_string=params).status_code)

            subtitle = client.get(denied_base + "/stream", query_string={**params, "subtitle_id": "private"})
            self.assertEqual(403, subtitle.status_code)
            rule = UserLibraryRule.query.one()
            db.session.delete(rule)
            db.session.commit()
            self.assertEqual(403, client.get(allowed_stream, query_string=params).status_code)
            resolve.assert_called_once()

    def test_shared_audio_session_stop_diagnostics_and_heartbeat_are_personal(self):
        reset_audio_transcode_runtime_state_for_tests()
        self.addCleanup(reset_audio_transcode_runtime_state_for_tests)
        app = self.create_app()
        resource, ticket = self._issue_user_ticket(app)
        viewer = User.query.filter_by(username="viewer").one()
        other = User(username="another-viewer", role=User.ROLE_USER, is_enabled=True)
        set_user_password(other, "password-123")
        db.session.add(other)
        db.session.flush()
        db.session.add(UserLibraryRule(user_id=other.id, library_id=Library.query.one().id, mode="allow"))
        db.session.commit()

        bob = app.test_client()
        alice = app.test_client()
        for client, user in ((bob, other), (alice, viewer)):
            login = client.post(
                "/api/v1/auth/login", json={"username": user.username, "password": "password-123"},
            )
            self.assertEqual(200, login.status_code)

        base = f"/api/v1/resources/{resource.id}/audio-transcode"
        params = {"session_id": "shared-device"}
        close_stream = Mock()
        stream = AudioTranscodeStream(
            iterator=iter([b"audio"]), profile=get_audio_transcode_profile("mp3"),
            options=AudioTranscodeOptions(), headers={}, resource_id=resource.id,
            session_id=params["session_id"], owner_user_id=viewer.id,
            _close_callback=close_stream,
        )
        stream.touch_history = Mock()
        with (
            patch("backend.app.api.player_routes.resolve_ffmpeg_binary", return_value="fake-ffmpeg"),
            patch("backend.app.api.player_routes.provider_factory.get_provider") as resolve_provider,
            patch("backend.app.api.player_routes.create_audio_transcode_stream", return_value=stream) as transcode,
        ):
            resolve_provider.return_value.get_ffmpeg_input.return_value = "https://drive.example/movie.mp4"
            response = app.test_client().get(base, query_string={**params, "ticket": ticket["ticket"]})
            self.assertEqual(200, response.status_code)
            self.assertEqual(b"audio", response.data)
            self.assertEqual(viewer.id, transcode.call_args.kwargs["owner_user_id"])

        bob_items = bob.get(base + "/diagnostics", query_string=params).get_json()["data"]["items"]
        self.assertEqual([], bob_items)
        alice_items = alice.get(base + "/diagnostics", query_string=params).get_json()["data"]["items"]
        self.assertEqual(1, len(alice_items))
        self.assertIsNone(alice_items[0]["input"]["url"])
        self.assertFalse(bob.delete(base, query_string=params).get_json()["data"]["stopped"])

        progress = {"resource_id": resource.id, "position_sec": 10, "total_duration": 120, **params}
        self.assertEqual(200, bob.post("/api/v1/user/history", json=progress).status_code)
        stream.touch_history.assert_not_called()
        response = bob.post("/api/v1/user/history", query_string={"ticket": ticket["ticket"]}, json=progress)
        self.assertEqual(200, response.status_code)
        stream.touch_history.assert_called_once()
        self.assertEqual({viewer.id, other.id}, {row.user_id for row in History.query.all()})
        self.assertTrue(alice.delete(base, query_string=params).get_json()["data"]["stopped"])
        close_stream.assert_called_once()

    def test_playback_ticket_rejects_non_ascii_without_server_error(self):
        app = self.create_app()
        resource, _ = self._issue_user_ticket(app)
        path = f"/api/v1/resources/{resource.id}/stream"
        client = app.test_client()
        for ticket in ("??.signature", "body.??"):
            response = client.get(path, query_string={"ticket": ticket})
            self.assertEqual(401, response.status_code)
            self.assertEqual(40130, response.get_json()["code"])

    def test_history_ticket_is_personal_and_rechecks_permissions(self):
        app = self.create_app()
        resource, data = self._issue_user_ticket(app)
        viewer = User.query.filter_by(username="viewer").one()
        other = User(username="other", role=User.ROLE_ADMIN, is_enabled=True)
        set_user_password(other, "password-123")
        db.session.add(other)
        db.session.commit()
        client = app.test_client()
        path = "/api/v1/user/history"
        payload = {"user_id": other.id, "resource_id": resource.id, "position_sec": 17, "total_duration": 90}
        def post(ticket=data["ticket"]):
            return client.post(path, query_string={"ticket": ticket}, json=payload)
        self.assertEqual(200, post().status_code)
        self.assertEqual(viewer.id, History.query.one().user_id)
        self.assertEqual(401, client.get(path, query_string={"ticket": data["ticket"]}).status_code)
        client.post("/api/v1/auth/login", json={"username": "other", "password": "password-123"})
        self.assertEqual(401, post("invalid").status_code)
        with patch("backend.app.services.playback_tickets.time.time", return_value=data["expires_at"] + 1):
            self.assertEqual(401, post().status_code)
        viewer.is_enabled = False
        db.session.commit()
        self.assertEqual(401, post().status_code)
        viewer.is_enabled = True
        db.session.commit()
        payload["position_sec"] = 29
        self.assertEqual(200, post().status_code)
        self.assertEqual(viewer.id, History.query.one().user_id)
        rule = UserLibraryRule.query.one()
        rule.mode = "deny"
        db.session.commit()
        payload["position_sec"] = 50
        self.assertIn(post().status_code, (403, 404))
        rule.mode = "allow"
        set_user_password(viewer, "changed-password")
        db.session.commit()
        self.assertEqual(401, post().status_code)
        self.assertEqual(29, History.query.one().progress)

    def test_ticket_endpoint_requires_authentication(self):
        app = self.create_app()
        response = app.test_client().post("/api/v1/auth/playback-ticket")

        self.assertEqual(401, response.status_code)
        self.assertEqual(40100, response.get_json()["code"])

    def test_user_ticket_authenticates_playback_without_cookie(self):
        app = self.create_app()
        resource, ticket_data = self._issue_user_ticket(app)

        response = app.test_client().get(
            f"/api/v1/resources/{resource.id}/streaming-qualities",
            query_string={"ticket": ticket_data["ticket"]},
        )

        self.assertEqual(400, response.status_code)
        self.assertEqual(40074, response.get_json()["code"])

    def test_user_ticket_authenticates_online_subtitle_search_and_download_without_cookie(self):
        app = self.create_app()
        resource, ticket_data = self._issue_user_ticket(app)
        client = app.test_client()

        with patch(
            "backend.app.api.player_routes.search_online_subtitles",
            return_value={"items": [], "count": 0},
        ) as search:
            search_response = client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search",
                query_string={"keyword": "ticket subtitle", "ticket": ticket_data["ticket"]},
            )
        with patch(
            "backend.app.api.player_routes.download_online_subtitle",
            return_value={
                "filename": "ticket.srt",
                "mime_type": "text/plain; charset=utf-8",
                "content": b"1\n00:00:00,000 --> 00:00:01,000\nTicket\n",
                "meta": {"provider_id": "subhd"},
            },
        ) as download:
            download_response = client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/download",
                query_string={"ticket": ticket_data["ticket"]},
                json={"candidate_id": "subhd:ticket", "download_index": 0},
            )

        self.assertEqual(200, search_response.status_code)
        search.assert_called_once()
        self.assertEqual(200, download_response.status_code)
        self.assertEqual("subhd", download_response.headers.get("X-Cyber-Subtitle-Provider"))
        self.assertIn(b"Ticket", download_response.data)
        download.assert_called_once()

    def test_admin_ticket_authenticates_online_subtitle_bind_and_delete_without_cookie(self):
        app = self.create_app(API_TOKEN="api-secret", AUTH_ENABLED=True)
        _user, resource = self._create_user_and_resource()
        issued = app.test_client().post(
            "/api/v1/auth/playback-ticket",
            headers={"Authorization": "Bearer api-secret"},
        )
        self.assertEqual(200, issued.status_code)
        ticket = issued.get_json()["data"]["ticket"]
        client = app.test_client()

        with patch(
            "backend.app.api.player_routes.bind_online_subtitle",
            return_value={"id": "subtitle-bound", "source": "online_bound"},
        ) as bind:
            bind_response = client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/bind",
                query_string={"ticket": ticket},
                json={"candidate_id": "subhd:ticket", "download_index": 0, "confirm": True},
            )
        with patch(
            "backend.app.api.player_routes.delete_bound_resource_subtitle",
            return_value={"id": "subtitle-bound", "deleted": True},
        ) as delete:
            delete_response = client.delete(
                f"/api/v1/resources/{resource.id}/subtitles/subtitle-bound",
                query_string={"ticket": ticket},
            )

        self.assertEqual(200, bind_response.status_code)
        self.assertEqual("subtitle-bound", bind_response.get_json()["data"]["id"])
        bind.assert_called_once()
        self.assertEqual(200, delete_response.status_code)
        self.assertTrue(delete_response.get_json()["data"]["deleted"])
        delete.assert_called_once()

    def test_invalid_and_expired_tickets_return_40130(self):
        app = self.create_app()
        resource, ticket_data = self._issue_user_ticket(app)
        client = app.test_client()

        invalid = client.get(
            f"/api/v1/resources/{resource.id}/streaming-qualities",
            query_string={"ticket": f"{ticket_data['ticket']}tampered"},
        )
        with patch(
            "backend.app.services.playback_tickets.time.time",
            return_value=ticket_data["expires_at"] + 1,
        ):
            expired = client.get(
                f"/api/v1/resources/{resource.id}/streaming-qualities",
                query_string={"ticket": ticket_data["ticket"]},
            )

        self.assertEqual(401, invalid.status_code)
        self.assertEqual(40130, invalid.get_json()["code"])
        self.assertEqual(401, expired.status_code)
        self.assertEqual(40130, expired.get_json()["code"])

    def test_api_token_can_issue_admin_playback_ticket(self):
        app = self.create_app(API_TOKEN="api-secret", AUTH_ENABLED=True)
        issued = app.test_client().post(
            "/api/v1/auth/playback-ticket",
            headers={"Authorization": "Bearer api-secret"},
        )
        self.assertEqual(200, issued.status_code)

        self.assertEqual(401, app.test_client().post(
            "/api/v1/user/history", query_string={"ticket": issued.get_json()["data"]["ticket"]}, json={}
        ).status_code)
        response = app.test_client().get(
            "/api/v1/resources/11111111-1111-1111-1111-111111111111/streaming-qualities",
            query_string={"ticket": issued.get_json()["data"]["ticket"]},
        )
        self.assertEqual(404, response.status_code)


if __name__ == "__main__":
    unittest.main()

"""Startup checks must reject HTTP success without a usable provider API."""
import importlib.util
import io
import json
from pathlib import Path
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('managed_storage_readiness', Path(__file__).parents[1] / 'scripts/wait_managed_storage.py')
readiness = importlib.util.module_from_spec(spec)
spec.loader.exec_module(readiness)


class Response(io.BytesIO):
    status = 200

    def __init__(self, payload):
        super().__init__(json.dumps(payload).encode())


class ReadinessTests(unittest.TestCase):
    def run_probe(self, payload):
        with patch.object(readiness, 'build_opener') as factory:
            factory.return_value.open.side_effect = lambda *a, **k: Response(payload)
            return readiness.wait_ready('http://127.0.0.1:5244', timeout=0.02, interval=0.001)

    def test_settings_object(self):
        self.assertEqual(self.run_probe({'code': 200, 'data': {'version': 'v4.2.9'}}), 'v4.2.9')

    def test_settings_list(self):
        self.assertEqual(self.run_probe({'code': 200, 'data': [{'key': 'version', 'value': 'v3.66.0'}]}), 'v3.66.0')

    def test_http_success_with_api_failure_blocks_startup(self):
        self.assertIsNone(self.run_probe({'code': 500, 'data': {'version': 'v4.2.9'}}))

    def test_unrelated_json_blocks_startup(self):
        for value in [{'code': 200, 'data': {}}, [], {'code': 200, 'data': 'unrelated'}]:
            with self.subTest(value=value):
                self.assertIsNone(self.run_probe(value))

    def test_transient_connection_error_retries(self):
        with patch.object(readiness, 'build_opener') as factory:
            factory.return_value.open.side_effect = [OSError('not listening'), Response({'code': 200, 'data': {'version': 'v4.2.9'}})]
            self.assertEqual(readiness.wait_ready('http://127.0.0.1:5245', timeout=1, interval=0), 'v4.2.9')

    def test_unavailable_dependency_times_out(self):
        with patch.object(readiness, 'build_opener') as factory:
            factory.return_value.open.side_effect = OSError('not listening')
            self.assertIsNone(readiness.wait_ready('http://127.0.0.1:5245', timeout=0.02, interval=0.001))


if __name__ == '__main__':
    unittest.main()

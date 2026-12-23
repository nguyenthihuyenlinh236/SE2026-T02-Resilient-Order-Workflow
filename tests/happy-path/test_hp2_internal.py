"""H08 integration guards. No containers, network, or test verdict from synthetic events."""
from copy import deepcopy
import os
import unittest
from unittest.mock import patch

import hp2_internal as h


class BrokerEvidence(unittest.TestCase):
    def setUp(self):
        empty = dict(queue=h.topology.QUEUE, consumers=0, ready=0, unacked=0, publish=0,
                     deliver_get=0, ack=0, redeliver=0)
        self.trace = dict(empty=empty, routed=dict(empty, ready=1, publish=1),
                          broker=dict(empty, publish=1, deliver_get=1, ack=1),
                          confirm_ack=True, returned=False, channel=dict(session="s", queue=h.topology.QUEUE, ack=1, deliver=1),
                          wire=dict(
                              delivery=dict(redelivered=False, channel_session="s",
                                            event_id="e", tag=1, seq=1),
                              intake_commit=dict(channel_session="s", event_id="e",
                                                 tag=1, seq=2, write_xid="750"),
                              ack=dict(channel_session="s", event_id="e",
                                       tag=1, seq=3, multiple=False)))

    def test_single_message_only(self):
        self.assertEqual(h.validate_broker(self.trace), 1)
        for phase, key in (("empty", "ready"), ("routed", "publish"), ("broker", "ack"),
                           ("broker", "redeliver"), ("broker", "consumers"), ("broker", "unacked")):
            with self.subTest(phase=phase, field=key), self.assertRaises(ValueError):
                damaged = deepcopy(self.trace)
                damaged[phase][key] += 1
                h.validate_broker(damaged)

    def test_no_confirm_or_return(self):
        for change in (dict(confirm_ack=False), dict(returned=True)):
            with self.assertRaises(ValueError):
                h.validate_broker(self.trace | change)

    def test_missing_or_wrong_authority(self):
        with patch.dict(os.environ, {}, clear=True), self.assertRaises(ValueError):
            h.broker("provision")
        with patch.object(h.topology, "ManagementAPI") as api, patch.dict(os.environ, {
                "RABBITMQ_API_URL": "http://remote:15672/api", "RABBITMQ_ADMIN_USERNAME": "test-broker-admin",
                "RABBITMQ_QUEUE_MAX_LENGTH_BYTES": "4096", "RABBITMQ_ADMIN_PASSWORD": "dummy",
                "RABBITMQ_PUBLISHER_PASSWORD": "dummy", "RABBITMQ_CONSUMER_PASSWORD": "dummy"}, clear=True):
            with self.assertRaises(ValueError):
                h.broker("provision")
            api.assert_not_called()

    def test_ack_from_another_channel_rejected(self):
        self.trace["channel"]["session"] = "other"
        with self.assertRaisesRegex(ValueError, "broker session"):
            h.validate_broker(self.trace)

    def test_missing_channel_counter(self):
        api = unittest.mock.Mock()
        api.request.side_effect = [
            [dict(user=h.topology.CONSUMER_DEFAULT, name="connection",
                  client_properties=dict(connection_name="notification-intake"))],
            [dict(user=h.topology.CONSUMER_DEFAULT, connection_details=dict(name="connection"),
                  number=1, name="channel")],
            dict(consumer_details=[dict(queue=dict(name=h.topology.QUEUE), ack_required=True, prefetch_count=1)],
                 message_stats=dict(deliver=1))]
        self.assertIsNone(h.channel_sample(api, "notification-intake/12345/1"))

    def test_missing_queue_counters(self):
        api = unittest.mock.Mock()
        api.request.return_value = dict(
            name=h.topology.QUEUE, vhost="/",
            messages_ready=0, messages_unacknowledged=0, consumers=0)
        row = h.sample(api)
        for key in ("publish", "ack", "deliver_get", "redeliver"):
            with self.subTest(key=key):
                self.assertIsNone(row[key])

    def test_boolean_channel_counter_rejected(self):
        for key in ("ack", "deliver"):
            damaged = deepcopy(self.trace)
            damaged["channel"][key] = True
            with self.subTest(key=key), self.assertRaises(ValueError):
                h.validate_broker(damaged)

    def test_boolean_queue_counter_rejected(self):
        damaged = deepcopy(self.trace)
        damaged["broker"]["ack"] = True
        with self.assertRaises(ValueError):
            h.validate_broker(damaged)

    def test_unbound_ack_rejected(self):
        for point, field, value in (
                ("ack", "event_id", "other"),
                ("ack", "channel_session", "other"),
                ("ack", "tag", 2),
                ("ack", "tag", True),
                ("ack", "multiple", True),
                ("ack", "seq", 2),
                ("intake_commit", "tag", 2),
                ("intake_commit", "seq", 4)):
            with self.subTest(point=point, field=field, value=value):
                damaged = deepcopy(self.trace)
                damaged["wire"][point][field] = value
                with self.assertRaises(ValueError):
                    h.validate_broker(damaged)

    def test_missing_ack_rejected(self):
        damaged = deepcopy(self.trace)
        del damaged["wire"]["ack"]
        with self.assertRaises(ValueError):
            h.validate_broker(damaged)

    def test_fresh_provision(self):
        row = dict(self.trace["empty"], publish=None, ack=None,
                   deliver_get=None, redeliver=None)
        self.assertTrue(h.matches("provision", row))
        for key in ("ready", "unacked", "consumers"):
            for value in (None, 1, True):
                with self.subTest(key=key, value=value):
                    self.assertFalse(h.matches("provision", row | {key: value}))
        for key in ("publish", "ack", "deliver_get", "redeliver"):
            for value in (1, False, -1):
                with self.subTest(key=key, value=value):
                    self.assertFalse(h.matches("provision", row | {key: value}))
        self.assertFalse(h.matches("routed", row))
        self.assertFalse(h.matches("acked", row))

    def test_routed_without_consumer_stats(self):
        row = dict(self.trace["routed"], ack=None,
                   deliver_get=None, redeliver=None)
        self.assertTrue(h.matches("routed", row))
        for key in ("ready", "publish", "unacked", "consumers"):
            for value in (None, True, -1, 2):
                with self.subTest(key=key, value=value):
                    self.assertFalse(h.matches("routed", row | {key: value}))
        for key in ("ack", "deliver_get", "redeliver"):
            for value in (1, False, -1):
                with self.subTest(key=key, value=value):
                    self.assertFalse(h.matches("routed", row | {key: value}))
        self.assertFalse(h.matches("acked", row))

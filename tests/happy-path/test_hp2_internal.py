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
                          wire=dict(delivery=dict(redelivered=False, channel_session="s")))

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

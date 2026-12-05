"""Publish a durable test marker over AMQP using the least-privilege publisher."""

from __future__ import annotations

import json
import os
import time
import uuid

import pika


def main() -> int:
    host = os.environ.get("RABBITMQ_HOST", "rabbitmq")
    username = os.environ.get("RABBITMQ_PUBLISHER_USERNAME", "order-outbox-publisher")
    password = os.environ["RABBITMQ_PUBLISHER_PASSWORD"]
    marker_id = f"volume-check-{time.time_ns()}-{uuid.uuid4().hex}"
    connection = pika.BlockingConnection(
        pika.ConnectionParameters(
            host=host,
            port=5672,
            virtual_host="/",
            credentials=pika.PlainCredentials(username, password),
            heartbeat=10,
            blocked_connection_timeout=10,
        )
    )
    try:
        channel = connection.channel()
        channel.confirm_delivery()
        confirmed = channel.basic_publish(
            exchange="row.events.v1",
            routing_key="order.confirmed.v1",
            body=json.dumps({"test": "rabbitmq-volume-restart", "id": marker_id}),
            properties=pika.BasicProperties(
                delivery_mode=2,
                content_type="application/json",
                message_id=marker_id,
            ),
            mandatory=True,
        )
        if confirmed is not True:
            raise RuntimeError("broker did not confirm the persistent marker")
        print(f"Persistent AMQP marker confirmed by publisher identity: {marker_id}")
    finally:
        if connection.is_open:
            connection.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

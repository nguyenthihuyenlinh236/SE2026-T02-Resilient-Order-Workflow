import asyncio
import itertools
import json
import re
import struct
import sys
import uuid
from datetime import datetime, timezone

connections = itertools.count(1)


def text(data, offset):
    size = data[offset]
    return data[offset+1:offset+1+size].decode('utf-8', 'replace'), offset + 1 + size


def message_id(data):
    flags = int.from_bytes(data[12:14], 'big')
    offset = 14
    for bit in (15, 14, 13, 12, 11, 10, 9, 8):
        if not flags & (1 << bit):
            continue
        if bit == 13:
            offset += int.from_bytes(data[offset:offset+4], 'big') + 4
        elif bit in (12, 11):
            offset += 1
        else:
            _, offset = text(data, offset)
    if flags & 128:
        try:
            return str(uuid.UUID(text(data, offset)[0]))
        except ValueError:
            pass
    return None


def label(value):
    if value == '' or re.fullmatch(r'(?:row\.[a-z0-9.\-]+|order\.[a-z0-9.\-]+|amq\.gen-[A-Za-z0-9_\-]+)', value):
        return value
    return '<redacted>'


async def connection(client, to_client):
    identifier = next(connections)
    server, to_server = await asyncio.open_connection(sys.argv[1], int(sys.argv[2]))
    pending = {}
    queue_by_channel = {}
    deliveries = {}
    publishes = {}
    confirms = {}

    def log(kind, channel, **fields):
        print(json.dumps(dict(utc=datetime.now(timezone.utc).isoformat(), kind=kind,
                              connection=identifier, channel=channel, **fields)), flush=True)

    async def pipe(source, target, client_side):
        if client_side:
            target.write(await source.readexactly(8))
            await target.drain()
        while True:
            header = await source.readexactly(7)
            kind, channel, size = struct.unpack('!BHI', header)
            data = await source.readexactly(size + 1)
            if kind == 1:
                method = struct.unpack_from('!HH', data)
                if client_side and method in ((60, 20), (60, 70)):
                    queue_by_channel[channel] = label(text(data, 6)[0])
                if client_side and method == (85, 10):
                    confirms.setdefault(channel, 0)
                if client_side and method == (60, 40):
                    exchange, offset = text(data, 6)
                    route, _ = text(data, offset)
                    sequence = None
                    if channel in confirms:
                        confirms[channel] += 1
                        sequence = confirms[channel]
                    pending[client_side, channel] = ('publish', dict(
                        exchange=label(exchange), route=label(route), sequence=sequence))
                if not client_side and method in ((60, 60), (60, 71)):
                    offset = text(data, 4)[1] if method == (60, 60) else 4
                    tag = int.from_bytes(data[offset:offset+8], 'big')
                    redelivered = bool(data[offset+8] & 1)
                    exchange, offset = text(data, offset+9)
                    route, _ = text(data, offset)
                    pending[client_side, channel] = ('delivery', dict(tag=tag, redelivered=redelivered,
                           exchange=label(exchange), route=label(route), queue=queue_by_channel.get(channel)))
                if method == (60, 80) or (not client_side and method == (60, 120)):
                    tag = int.from_bytes(data[4:12], 'big')
                    tracked = deliveries if client_side else publishes
                    multiple = bool(data[12] & 1)
                    event = 'ack_to_broker' if client_side else (
                        'publisher_confirm' if method == (60, 80) else 'publisher_nack')
                    if multiple:
                        tags = sorted(t for ch, t in tracked if ch == channel and (tag == 0 or t <= tag))
                    else:
                        tags = [tag]
                    ids = [tracked.pop((channel, t), {}).get('message_id') for t in tags]
                    log(event, channel, tag=tag, multiple=multiple,
                        matched=[dict(tag=t, message_id=i) for t, i in zip(tags, ids)])
            if kind == 2 and (client_side, channel) in pending:
                name, fields = pending.pop((client_side, channel))
                fields['message_id'] = message_id(data)
                if name == 'delivery':
                    deliveries[channel, fields['tag']] = fields
                if name == 'publish' and fields['sequence'] is not None:
                    publishes[channel, fields['sequence']] = fields
                log(name, channel, **fields)
            target.write(header + data)
            await target.drain()

    tasks = [asyncio.create_task(pipe(client, to_server, True)),
             asyncio.create_task(pipe(server, to_client, False))]
    done, waiting = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
    for task in waiting:
        task.cancel()
    for task in done:
        error = task.exception()
        if error and not isinstance(error, (asyncio.IncompleteReadError, ConnectionResetError)):
            log('proxy_error', 0, error=type(error).__name__)
    to_server.close()
    to_client.close()


async def main():
    listener = await asyncio.start_server(connection, '127.0.0.1', 0)
    print(listener.sockets[0].getsockname()[1], flush=True)
    async with listener:
        await listener.serve_forever()


asyncio.run(main())

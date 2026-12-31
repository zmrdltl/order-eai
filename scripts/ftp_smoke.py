"""로컬 FTP에서 새 파일 전송, 응답 유실, 재시작과 중복 실행을 확인한다."""
import contextlib
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import logging
import math
import os
from pathlib import Path
import queue
import re
import secrets
import socket
import statistics
import subprocess
import tempfile
import threading
import time

from pyftpdlib.authorizers import DummyAuthorizer
from pyftpdlib.handlers import FTPHandler
from pyftpdlib.servers import FTPServer

ROOT = Path(__file__).resolve().parents[1]
SAMPLE = (ROOT / 'scripts/orders.xml').read_bytes()
PAPER = next(line for line in SAMPLE.splitlines() if b'<ITEM_ID>paper</ITEM_ID>' in line)
HELD = PAPER.replace(b'buyer1', b'other').replace(b'paper', b'folder')
DATA = SAMPLE.replace(b'</orders>', PAPER + HELD + b'</orders>')
STATES = {'A000': 'SENT', 'A001': 'SENT', 'A002': 'SENT', 'A003': 'BLOCKED'}
HOST = '127.0.0.1'


@contextlib.contextmanager
def start(work, options, *, check_lock=False, ftp_failures=()):
    command = [ROOT / 'build/install/order-eai/bin/order-eai']
    env = {k: v for k, v in os.environ.items() if not k.startswith('ORDER_EAI_')}
    jdk = ROOT / 'local/tools/jdk/Contents/Home'
    if (jdk / 'bin/java').is_file():
        env['JAVA_HOME'] = str(jdk)
    process = subprocess.Popen(command, cwd=work, env=env | options,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    lines = queue.Queue()
    logs = []

    def collect():
        for line in process.stdout:
            logs.append(line)
            if line.startswith('Listening on '):
                lines.put(int(line.rsplit(':', 1)[1]))
        lines.put(None)

    reader = threading.Thread(target=collect, daemon=True)
    reader.start()
    try:
        port = lines.get(timeout=15)
        assert port, "application did not start"
        if check_lock:
            second = subprocess.run(command, cwd=work, env=env | options, capture_output=True, timeout=15, text=True)
            resource = '주문번호 기록을' if options.get('ORDER_EAI_DB') == 'local-oracle' else '내장 DB를'
            assert second.returncode == 1 and f'다른 앱이 {resource} 사용 중입니다.' in second.stderr, 'second writer'
            logs.extend([second.stdout, second.stderr])
        yield port
        if check_lock:
            if options.get('ORDER_EAI_DB') != 'local-oracle':
                assert (work / 'run/shipping.mv.db').is_file(), '기존 배송 DB 경로 확인'
            areas = {parts[1] for line in logs if len(parts := line.split()) >= 2}
            assert {'api', 'order', 'shipment', 'export'} <= areas, '처리 단계별 로그 확인'
    finally:
        process.terminate()
        try:
            process.wait(timeout=12)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
            raise
        reader.join(3)
        assert not any(value in ''.join(logs) for value in ['buyer1', '테스트', '가상 배송지', '만년필',
                       options['ORDER_EAI_FTP_PASSWORD'], '가상담당자', 'report-1', 'report-2', 'report-3', '<HEADER>', '<ITEM>']), 'sensitive log content'
    stages = re.findall(r' export [0-9a-f]{64} (FTP_[A-Z_]+) ', ''.join(logs))
    assert tuple(stages) == ftp_failures, stages


def call(port, method, path, body=None, headers=None):
    connection = http.client.HTTPConnection(HOST, port, timeout=10)
    try:
        connection.request(method, path, body=body, headers=headers or {})
        response = connection.getresponse()
        return response.status, json.loads(response.read())
    finally:
        connection.close()


def await_state(port, order_id, state, timeout=12):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        code, result = call(port, 'GET', '/orders/' + order_id)
        if code == 200 and result['status'] == state:
            assert ('배송 DB에 주문을 반영' if state == 'SENT' else '배송을 보류') in result['message']
            return result['receipt']
        time.sleep(.05)
    raise AssertionError("state timeout")


def measure_endpoints(work, options, drop):
    """한 번에 70개씩 주문하고, 배송 조회와 회계 파일 전송을 따로 측정한다."""
    work.mkdir()
    database = options.get('ORDER_EAI_DB', 'H2')
    options = options | dict(ORDER_EAI_APPLICANT_KEY='load_' + secrets.token_hex(8), ORDER_EAI_PERIOD='2')
    xml = SAMPLE[:SAMPLE.index(PAPER)] + (PAPER * 9 + HELD) * 7 + b'</orders>'
    orders = {}
    timings = {}
    existing = set(drop.iterdir())
    reports = set()

    def timed(label, *args, **kwargs):
        begin = time.perf_counter()
        status, result = call(port, *args, **kwargs)
        timings.setdefault(label, []).append((time.perf_counter() - begin) * 1000)
        return status, result

    with start(work, options) as port:
        for n in range(10):
            headers = {'Content-Type': 'application/xml', 'Idempotency-Key': f'cart-load-{n}'}
            code, result = timed('POST_orders_70', 'POST', '/orders', xml, headers)
            assert code == 201 and result['batch']['savedItems'] == 70 and result['batch']['unmatchedItems'] == 7
            for row in result['batch']['rows']:
                assert row['status'] == 'CREATED'
                state = 'BLOCKED' if row['itemIndex'] % 10 == 0 else 'SENT'
                orders[row['orderId']] = (row['receipt'], state)
            code, replay = timed('POST_orders_70_replay', 'POST', '/orders', xml, headers)
            assert code == 200 and replay['batch']['rows'] == [row | {'status': 'REPLAY'} for row in result['batch']['rows']]
        assert len(orders) == 700
        assert len({receipt for receipt, _ in orders.values()}) == 700
        assert sum(state == 'BLOCKED' for _, state in orders.values()) == 70
        last = max(key for key, (_, state) in orders.items() if state == 'SENT')
        submitted = time.perf_counter()
        assert await_state(port, last, 'SENT', timeout=30) == orders[last][0]
        drain = time.perf_counter() - submitted

        def lookup(key):
            code, result = timed('GET_order', 'GET', '/orders/' + key)
            assert code == 200 and (result['receipt'], result['status']) == orders[key]

        with ThreadPoolExecutor(max_workers=4) as pool:
            list(pool.map(lookup, orders))
        for n in range(20):
            headers = {'Idempotency-Key': f'export-load-{n}'}
            code, result = timed('POST_exports_new', 'POST', '/exports', headers=headers)
            assert code == 201 and result['status'] == 'SENT'
            assert result['reportAction'] == 'GENERATED'
            receipt = result['receipt']
            reports.add(receipt)
            code, replay = timed('POST_exports_replay', 'POST', '/exports', headers=headers)
            assert code == 200 and replay['status'] == 'SENT' and replay['receipt'] == receipt
            assert replay['reportAction'] == 'REPLAYED'

    files = set(drop.iterdir()) - existing
    assert len(files) == len(reports) == 20
    for file in files:
        receipt = file.name.split('_')[1]
        reports.remove(receipt)
        rows = [f"{receipt},{key},{'paper' if state == 'SENT' else 'folder'},2500\r\n"
                for key, (_, state) in sorted(orders.items())]
        assert file.read_bytes() == ('report_id,order_id,item_id,price\r\n' + ''.join(rows)).encode()
    print(f'{database} shipment interval=2s sent=630 blocked=70 drain={drain:.3f}s')
    for label, times in timings.items():
        times.sort()
        p95 = times[math.ceil(len(times) * .95) - 1]
        print(f'{database} {label} n={len(times)} median={statistics.median(times):.2f}ms '
              f'p95={p95:.2f}ms max={times[-1]:.2f}ms')
    return options['ORDER_EAI_APPLICANT_KEY']


def run(work, database=None):
    drop = work / 'remote'
    drop.mkdir()
    (drop / 'untouched.csv').write_bytes(b'original')
    commands = []
    refuse_listing = threading.Event()
    refuse_store = threading.Event()
    refuse_verification = threading.Event()
    drop_reply = threading.Event()
    lost_reply = threading.Event()
    password = secrets.token_urlsafe(24)
    accounts = DummyAuthorizer()
    accounts.add_user('demo', password, str(drop), perm='wl')

    class Handler(FTPHandler):
        authorizer = accounts

        def respond(self, resp, *args, **kwargs):
            if resp.startswith('226 ') and commands[-1] == 'STOR':
                if drop_reply.is_set():
                    drop_reply.clear()
                    lost_reply.set()
                    self.close_when_done()
                    return
                if refuse_verification.is_set():
                    refuse_listing.set()
            return super().respond(resp, *args, **kwargs)

        def process_command(self, cmd, *args, **kwargs):
            if cmd == 'STOR':
                destination = Path(args[0])
                assert not destination.exists()
                assert re.fullmatch(r'가상담당자_[a-f0-9]{64}_[0-9a-f-]{36}\.csv', destination.name)
            commands.append(cmd)
            if cmd == 'STOR' and refuse_store.is_set():
                self.respond('550 Upload denied')
                return
            if cmd == 'NLST' and refuse_listing.is_set():
                self.respond('550 Listing unavailable')
                return
            return super().process_command(cmd, *args, **kwargs)

    server = FTPServer((HOST, 0), Handler)
    stopped = threading.Event()
    failures = []

    def serve():
        try:
            while not stopped.is_set():
                server.serve_forever(timeout=.05, blocking=False, handle_exit=False)
        except Exception as problem:
            failures.append(type(problem).__name__)
        finally:
            server.close_all()

    thread = threading.Thread(target=serve, daemon=True)
    thread.start()
    options = dict(ORDER_EAI_APPLICANT_NAME='가상담당자', ORDER_EAI_UPLOAD='local-ftp', ORDER_EAI_FTP_PORT=str(server.socket.getsockname()[1]),
                   ORDER_EAI_FTP_USER='demo', ORDER_EAI_FTP_PASSWORD=password, ORDER_EAI_PERIOD='1')
    if database is not None:
        options.update(database)
    try:
        stages = ('FTP_LIST_FAILED', 'FTP_STORE_REJECTED', 'FTP_ACK_FAILED', 'FTP_VERIFY_FAILED')
        with start(work, options, check_lock=True, ftp_failures=stages) as port:
            with socket.create_connection((HOST, port), timeout=5) as client:
                client.sendall(b'POST /orders HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/xml\r\n'
                               b'Idempotency-Key: cart-01\r\nConnection: close\r\nContent-Length: ' + str(len(DATA)).encode() + b'\r\n\r\n' + DATA)
                client.shutdown(socket.SHUT_WR)
                # 첫 응답을 읽지 않고 별도 요청으로 저장 결과를 확인한다.
                receipts = {n: await_state(port, n, state) for n, state in STATES.items()}
            # 전송 전 목록 조회가 막히면 업로드를 보류한다. 같은 키로 다시 요청하면 한 번만 보낸다.
            refuse_listing.set()
            code, waiting = call(port, 'POST', '/exports', headers={'Idempotency-Key': 'report-1'})
            assert (code, waiting['status']) == (503, 'READY')
            assert "같은 키" in waiting["message"]
            assert commands.count('NLST') == 1 and 'STOR' not in commands
            refuse_listing.clear()
            refuse_store.set()
            code, refused = call(port, 'POST', '/exports', headers={'Idempotency-Key': 'report-1'})
            assert (code, refused['status']) == (503, 'READY')
            assert refused['receipt'] == waiting['receipt'] and commands.count('STOR') == 1
            assert list(drop.iterdir()) == [drop / 'untouched.csv']
            refuse_store.clear()
            status, job = call(port, 'POST', '/exports', headers={'Idempotency-Key': 'report-1'})
            assert waiting['receipt'] == job['receipt']
            assert (status, job['status']) == (201, 'SENT'), (status, job['status'])
            drop_reply.set()
            code, uncertain = call(port, 'POST', '/exports', headers={'Idempotency-Key': 'report-2'})
            assert lost_reply.is_set() and (code, uncertain['status']) == (409, 'UNCERTAIN')
            assert '재전송하지 말고' in uncertain['message']
            assert job['reportAction'] == 'RETRIED' and '처음 만든 CSV' in job['message']
            assert uncertain['receipt'] != job['receipt']
            assert commands.count('STOR') == 3
            # 업로드 후 목록 조회가 막힌 경우도 재시작해 같은 키로 확인한다.
            refuse_verification.set()
            code, unverified = call(port, 'POST', '/exports', headers={'Idempotency-Key': 'report-3'})
            assert (code, unverified['status']) == (409, 'UNCERTAIN')
            refuse_verification.clear()
            refuse_listing.clear()
            assert commands.count('STOR') == 4
        with start(work, options) as port:
            status, order = call(port, 'POST', '/orders', DATA, {'Content-Type': 'application/xml', 'Idempotency-Key': 'cart-01'})
            assert (status, order['status']) == (200, 'ACCEPTED_WITH_WARNINGS')
            assert order['batch']['savedItems'] == order['batch']['totalItems'] == 4
            issue, = order['batch']['issues']
            assert (issue['code'], issue['index']) == ('MISSING_HEADER', 4)
            assert '고객 ID' in issue['message'] and '배송 보류' in order['message']
            rows = order['batch']['rows']
            assert len(rows) == 4 and all(row['status'] == 'REPLAY' for row in rows)
            assert [(row['itemIndex'], row['orderId']) for row in rows] == list(enumerate(STATES, 1))
            assert {row['orderId']: row['receipt'] for row in rows} == receipts
            code, conflict = call(port, 'POST', '/orders', SAMPLE,
                                  {'Content-Type': 'application/xml', 'Idempotency-Key': 'cart-01'})
            assert (code, conflict['status']) == (409, 'CONFLICT')
            assert all(await_state(port, n, STATES[n]) == receipt for n, receipt in receipts.items())
            code, replay = call(port, 'POST', '/exports', headers={'Idempotency-Key': 'report-1'})
            assert (code, replay['status'], replay['receipt']) == (200, 'SENT', job['receipt'])
            assert replay['reportAction'] == 'REPLAYED'
            assert '다시 보내지 않았습니다' in replay['message']
            assert call(port, 'POST', '/exports', headers={'Idempotency-Key': 'report-2'}) == (409, uncertain)
            assert call(port, 'POST', '/exports', headers={'Idempotency-Key': 'report-3'}) == (409, unverified)
        files = list(drop.iterdir())
        assert len(files) == 4 and (drop / 'untouched.csv').read_bytes() == b'original'
        uploads = {p.read_bytes() for p in files if p.name != 'untouched.csv'}
        expected = {('report_id,order_id,item_id,price\r\n' + report['receipt']
                     + ',A000,paper,2500\r\n' + report['receipt'] + ',A001,pen,16000\r\n'
                     + report['receipt'] + ',A002,paper,2500\r\n'
                     + report['receipt'] + ',A003,folder,2500\r\n').encode()
                    for report in (job, uncertain, unverified)}
        assert uploads == expected
        assert all('가상담당자_' in p.name for p in files if p.name != 'untouched.csv')
        assert commands.count('NLST') == 7
        # 새 작업 경로에서 기존 보고서와 같은 접수번호가 보이면 업로드를 보류한다.
        other = work / 'restart'
        other.mkdir()
        with start(other, options, ftp_failures=('FTP_RECEIPT_FOUND',)) as port:
            code, duplicate = call(port, 'POST', '/exports', headers={'Idempotency-Key': 'report-1'})
            assert code == 409 and duplicate['status'] == 'UNCERTAIN'
            assert duplicate['receipt'] == job['receipt']
        assert commands.count('NLST') == 8
        assert commands.count('STOR') == 4
        load_key = measure_endpoints(work / 'load', options, drop)
        assert commands.count('STOR') == 24 and not set(commands).intersection({'STOU', 'APPE', 'DELE', 'RETR', 'RNFR', 'RNTO'})
    finally:
        stopped.set()
        thread.join(3)
        assert not thread.is_alive() and not failures, 'FTP fixture did not stop cleanly'
    print('PASS: 주문 4건, 배송 3건, 배송 보류 1건, CSV 4행, 요청 재전송과 충돌, 중복 실행 차단, FTP 거절과 응답 유실, CSV 내용과 파일명, 처리 로그')
    return load_key


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('Run with assertions enabled')
    logging.disable(logging.CRITICAL)
    with tempfile.TemporaryDirectory() as directory:
        run(Path(directory))

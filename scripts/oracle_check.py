"""일회용 Oracle 두 곳과 로컬 FTP에서 주문, 배송, 회계, 부하 시험을 실행한다."""
from contextlib import ExitStack
import argparse
import logging
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time

import ftp_smoke

IMAGE = "gvenzl/oracle-free@sha256:cebd977833411a42170777d8e9ccf616a028a2bb137ae96498354ab6c7510268"
ROOT = Path(__file__).resolve().parents[1]
ENV = {k: v for k, v in os.environ.items() if not k.startswith("ORDER_EAI_")}
TAG = "order-eai-" + secrets.token_hex(6)
CREATED = {"ORDERS": "CREATE_TIME", "SHIPMENTS": "CREATE_DATE"}


def docker(*args, sql=None, extra=None, timeout=60):
    result = subprocess.run(["docker", *args], input=sql, env=ENV | (extra or {}), timeout=timeout,
                            text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    errors = re.findall(r"(?:ORA|SP2|TNS)-\d+", result.stdout) if sql else []
    if result.returncode or errors:
        raise RuntimeError(f"Docker {args[0]} 실패 {errors[:2]}")
    return result.stdout.strip()


def query(container, statement):
    sql = """whenever sqlerror exit failure
whenever oserror exit failure
set heading off feedback off pagesize 0 linesize 250 verify off define off
alter session set container=FREEPDB1;
""" + statement + "\nexit\n"
    return docker("exec", "-i", container, "sqlplus", "-s", "/", "as", "sysdba", sql=sql)


def password():
    return "T9z" + secrets.token_hex(12)


def remove(container):
    if docker("inspect", "--format", '{{index .Config.Labels "order-eai.test"}}', container) == TAG:
        docker("rm", "-fv", container)


def start(stack, side):
    container = docker("run", "--name", TAG + "-" + side.lower(), "--network", TAG,
                       "--label", "order-eai.test=" + TAG, "--shm-size=1g", "--memory=3g", "--cpus=2",
                       "-p", "127.0.0.1::1521", "-d", "-e", "ORACLE_PASSWORD", "--pull=never", IMAGE,
                       extra={"ORACLE_PASSWORD": password()})
    if not re.fullmatch("[0-9a-f]{64}", container):
        raise RuntimeError("컨테이너 식별자를 확인할 수 없습니다.")
    stack.callback(remove, container)
    return container


def prepare(container, side, table):
    deadline = time.monotonic() + 240
    while time.monotonic() < deadline:
        if docker("inspect", "--format", "{{.State.Running}}", container) != "true":
            raise RuntimeError("Oracle이 시작 중에 종료됐습니다.")
        ready = subprocess.run(["docker", "exec", container, "healthcheck.sh"], env=ENV, timeout=20,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if ready.returncode == 0:
            break
        time.sleep(2)
    else:
        raise TimeoutError("Oracle 시작 시간 초과")
    binding = docker("port", container, "1521/tcp")
    if not re.fullmatch(r"127\.0\.0\.1:\d+", binding):
        raise RuntimeError("루프백 전용 포트를 확인하세요.")
    secret = password()
    ddl = (ROOT / "src/main/resources" / (side.lower() + ".sql")).read_text(encoding="utf-8")
    query(container, f"""create user EAI_OWNER no authentication default tablespace users quota 64M on users;
create user EAI_TEST identified by "{secret}";
grant create session to EAI_TEST;
alter session set current_schema=EAI_OWNER;
{ddl}
grant select,insert,update on EAI_OWNER.{table} to EAI_TEST;
create synonym EAI_TEST.{table} for EAI_OWNER.{table};""")
    version = query(container, "select version_full from v$instance;")
    assert re.fullmatch(r"[\d.]+", version)
    definitions = query(container, """select column_name||' '||data_type||' '||
case when data_type='VARCHAR2' then data_length||' '||char_used||' ' end||nullable
from dba_tab_columns where owner='EAI_OWNER' order by column_id;""")
    columns = re.findall(r"(\w+)\s+VARCHAR2\(100\)", ddl)
    assert len(columns) == (9 if side == "ORDERS" else 5)
    created = CREATED[side]
    expected = [
        [column, "VARCHAR2", "100", "B", "N" if i < 2 else "Y"] for i, column in enumerate(columns)]
    expected.append([created, "TIMESTAMP(6)", "Y"])
    assert [line.split() for line in definitions.splitlines()] == expected
    assert query(container, f"""select data_default from dba_tab_columns
where owner='EAI_OWNER' and table_name='{table}' and column_name='{created}';""") == "SYSDATE"
    pk = query(container, """select c.column_name from dba_cons_columns c join dba_constraints k
on c.constraint_name=k.constraint_name and c.owner=k.owner
where k.owner='EAI_OWNER' and k.constraint_type='P' order by c.position;""")
    assert pk.split() == columns[:2]
    print(f"Oracle {version} {table} 컬럼 {len(expected)}개와 기본키, {created} 기본값 확인", flush=True)
    values = dict(USER="EAI_TEST", PORT=binding.split(":")[1], SERVICE="FREEPDB1", PASSWORD=secret)
    return {"ORDER_EAI_" + side + "_" + k: v for k, v in values.items()}


def check_today(container, side, table):
    # 일회용 DB에서 시각 경계와 다른 사용자의 행을 넣고 실제 조회 파일을 실행한다.
    created = CREATED[side]
    keys = "ORDER_ID" if side == "ORDERS" else "ORDER_ID, SHIPMENT_ID"
    report = (ROOT / "scripts" / f"today-{side.lower()}.sql").read_text(encoding="utf-8")
    report = report.strip().removesuffix(";")
    rows = [
        ("A000", "mine", "TRUNC(SYSDATE) - INTERVAL '1' SECOND"),
        ("A001", "mine", "TRUNC(SYSDATE)"),
        ("A002", "mine", "CAST(TRUNC(SYSDATE) + 1 AS TIMESTAMP) - INTERVAL '0.000001' SECOND"),
        ("A003", "mine", "TRUNC(SYSDATE) + 1"),
        ("A004", "other", "TRUNC(SYSDATE)"),
    ]
    inserts = []
    for number, owner, instant in rows:
        ids = f"'{number}'" if side == "ORDERS" else f"'{number}', '{number}'"
        inserts.append(f"into {table} ({keys}, APPLICANT_KEY, {created}) values ({ids}, '{owner}', {instant})")
    result = query(container, f"""alter session set current_schema=EAI_OWNER;
variable applicant_key varchar2(100)
exec :applicant_key := 'mine';
insert all {' '.join(inserts)} select 1 from dual;
select order_id from ({report}) order by order_id;
rollback;""")
    assert result.split() == ["A001", "A002"], f"{table} 당일 조회 범위 오류"


def verify(baseline):
    if not __debug__ or os.environ.get("DOCKER_HOST") or os.environ.get("DOCKER_CONTEXT"):
        raise RuntimeError("기본 로컬 Docker와 Python 검사 모드에서 실행하세요.")
    if not docker("context", "inspect", "--format", "{{.Endpoints.docker.Host}}").startswith("unix://"):
        raise RuntimeError("로컬 Docker 소켓이 필요합니다.")
    os.umask(0o077)
    logging.disable(logging.CRITICAL)
    if subprocess.run(["docker", "image", "inspect", IMAGE], env=ENV,
                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
        docker("pull", IMAGE, timeout=900)
    tables = {"ORDERS": "ORDER_TB", "SHIPMENTS": "SHIPMENT_TB"}
    with ExitStack() as stack:
        docker("network", "create", TAG)
        stack.callback(docker, "network", "rm", TAG)
        instances = {side: start(stack, side) for side in tables}
        key = "test_" + secrets.token_hex(8)
        settings = dict(ORDER_EAI_DB="local-oracle", ORDER_EAI_APPLICANT_KEY=key,
                        ORDER_EAI_ORACLE_CHECK="disposable")
        for side, container in instances.items():
            settings.update(prepare(container, side, tables[side]))
        # Gradle이 준비한 클래스 경로에서 JUnit을 직접 실행한다.
        task = "oracleBaseline" if baseline else "oracleTest"
        tests = ["--select-method=eai.OracleLoadCheck#single"] if baseline else [
            "--select-class=eai.OracleCheck", "--select-method=eai.OracleLoadCheck#compare"]
        java = Path(ENV["JAVA_HOME"]) / "bin/java"
        subprocess.run([java, "-ea", "org.junit.platform.console.ConsoleLauncher", "execute",
                        "--disable-banner", "--details=summary", "--fail-if-no-tests",
                        "--reports-dir=build/test-results/" + task, *tests],
                       cwd=ROOT, env=ENV | settings, check=True, timeout=1200)
        if baseline:
            return
        with tempfile.TemporaryDirectory() as folder:
            load_key = ftp_smoke.run(Path(folder), settings)
        assert re.fullmatch('load_[a-f0-9]{16}', load_key)
        # HTTP로 확인한 배송 상태를 별도 DB에 실제로 저장된 행과 대조한다.
        sent = query(instances["ORDERS"], f"""select cast(ORDER_ID||' '||ITEM_ID||' '||asciistr(ADDRESS) as varchar2(150))
from EAI_OWNER.ORDER_TB where APPLICANT_KEY='{load_key}' and STATUS='SENT' order by ORDER_ID;""")
        shipped = query(instances["SHIPMENTS"], f"""select cast(ORDER_ID||' '||ITEM_ID||' '||asciistr(ADDRESS) as varchar2(150))
from EAI_OWNER.SHIPMENT_TB where APPLICANT_KEY='{load_key}' order by ORDER_ID;""")
        assert len(sent.splitlines()) == 630 and sent == shipped
        assert query(instances["ORDERS"], f"""select count(*)||' '||count(case when STATUS='BLOCKED' then 1 end)
from EAI_OWNER.ORDER_TB where APPLICANT_KEY='{load_key}';""").split() == ['700', '70']
        print("Oracle 두 곳에서 배송 반영 630건의 주문번호·상품번호·주소와 보류 70건을 확인했습니다.")
        for side, container in instances.items():
            expected = "4" if side == "ORDERS" else "3"
            counts = query(container, f"""select count(*)||' '||count({CREATED[side]})
from EAI_OWNER.{tables[side]} where APPLICANT_KEY='{key}';""")
            assert counts.split() == [expected, expected]
            check_today(container, side, tables[side])
        assert query(instances["ORDERS"], f"""select count(*) from EAI_OWNER.ORDER_TB
where APPLICANT_KEY='{key}' and ORDER_ID='A003' and STATUS='BLOCKED' and USER_ID='other'
and NAME is null and ADDRESS is null;""") == "1"
        print("Oracle 주문 4건, 배송 3건, 배송 보류 1건과 두 테이블의 자동 시각 기록·당일 조회를 확인했습니다.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--baseline", action="store_true", help="별도 DB에서 직접 연결과 풀을 비교한다.")
    verify(parser.parse_args().baseline)

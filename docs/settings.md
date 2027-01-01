# 실행 설정과 오류 확인

## 설정을 마친 PC

`issued` 모드에서 `./start`를 실행하면 대기 주문을 바로 처리한다. `./start check`는 DB와 FTP에 접속하지 않고 접속 정보와 주문 XML을 검사한다. `issued`에서는 두 명령 모두 주소 세 곳을 설정값과 대조한다. 하나라도 빠지거나 다르면 중단한다.

| 경로 | 용도 |
| --- | --- |
| `.env.local` | 실행 모드, 포트, 배송 주기, 접속 주소를 직접 지정하는 파일 |
| `local/access-response.json` | DB·FTP 접속 정보와 주문 XML이 든 발급 응답 원본 |
| `local/run/` | 앱이 주문번호 배정 기록과 회계 파일, 전송 이력을 저장하는 폴더 |

`.env.local`과 `local/`은 모두 [Git에서 제외한다](../.gitignore). 소스만 공유하려면 `git archive --format=zip -o order-eai.zip HEAD`를 쓴다.

## Postman으로 확인하기

`BASE_URL`에 **이 PC에서 실행한 Java 앱의 주소**를 넣는다. `ECONNREFUSED`가 뜨면 앱이 실행 중인지, 포트가 터미널의 `Listening on` 뒤에 나온 값과 같은지 확인한다.

1. **주문 접수** — `POST {{BASE_URL}}/orders`의 **Body → binary**에서 `~/Postman/files/order-eai-issued.xml`을 선택한다. 파일 이름이 이미 지정돼 있으면 그대로 보낸다. `Content-Type`은 `application/xml; charset=EUC-KR`로 지정한다.
2. **배송 확인** — 접수 응답의 주문번호로 `GET {{BASE_URL}}/orders/{orderId}`를 호출한다. `SENT`는 조회한 주문 한 건의 결과다.
3. **회계 파일 전송** — `POST {{BASE_URL}}/exports`를 본문 없이 보낸다. [응답 코드](#회계-파일-전송)로 새 파일을 보냈는지 확인한다.

**새 주문이 없어도 3번만 실행해 회계 파일을 보낼 수 있다.** 전송이 끝난 요청의 키를 다시 쓰면 이전 결과만 조회한다. 최신 목록을 보내려면 3번의 `Idempotency-Key`만 새 값으로 바꿔 요청한다.

**폴더를 자동 실행하면** Postman이 다음 두 가지를 확인한다.

- **2번**에서 모든 주문의 접수번호와 배송 상태를 대조한다. 예상한 배송 보류는 정상으로 센다. 주문 접수나 배송 확인에 실패하면 3번을 보내지 않는다.
- **3번**은 새 CSV를 만들어 전송한 경우(`201 SENT`, `reportAction: GENERATED`)에만 통과한다. 1번에서 주문을 재전송해도 기준은 같다. `RETRIED`와 `REPLAYED`는 이전 목록을 사용하므로 이 검사를 통과하지 못한다.

재전송을 확인하려면 **Headers**에서 첫 요청부터 [`Idempotency-Key`](../README.md#api)를 지정한다. 키 없이 두 번 보내면 두 번 모두 새 요청으로 처리한다.

`issued` 모드에서 앱은 발급 응답의 `SAMPLE_DATA`를 풀어 `~/Postman/files/order-eai-issued.xml`에 쓴다. 앱을 종료하면 이번 실행에서 만든 파일만 지운다. `./start check`는 파일을 만들지 않는다.

`ENOENT`가 뜨면 Postman이 요청을 보내기 전에 파일을 찾지 못한 것이다. 앱의 `Listening on`이 뜬 후 Postman의 **Settings → General → Working directory**가 `~/Postman/files`인지 확인한다. 같은 이름의 파일이 남아 있으면 앱이 덮어쓰지 않으므로 기존 앱을 종료하고 파일의 출처를 확인한다.

## 처음 설정할 때

빌드와 실행에는 JDK 17 정식 버전 17.0.21.1 이상이 필요하다. `JAVA_HOME`에 설치 경로를 지정한다. [Corretto 17.0.21.1.2](https://github.com/corretto/corretto-17/releases/tag/17.0.21.1.2)로 검증했다. `local/tools/jdk/Contents/Home`에 JDK가 있으면 이 버전을 우선 사용한다.

포트를 고정하거나 외부 서버에 연결하려면 [예시 파일](../.env.example)을 복사한다. 기존 파일은 덮어쓰지 않는다.

```sh
cp -n .env.example .env.local
chmod 600 .env.local
```

한 줄에 `이름=값` 하나씩 적는다. 따옴표와 `export`는 쓰지 않는다.

| 변수 | 설정 |
| --- | --- |
| `ORDER_EAI_MODE` | `embedded`는 내장 DB, `issued`는 외부 Oracle과 FTP |
| `ORDER_EAI_PORT` | 예시 파일은 18080. 생략하거나 0으로 두면 빈 포트를 고른다. |
| `ORDER_EAI_PERIOD` | 배송 작업이 끝난 뒤 기다릴 시간. 기본 2초, 최소 1초 |

### 외부 Oracle과 FTP

발급 응답 원본을 `local/access-response.json`에 저장한다. `.env.local`에는 `ORDER_EAI_MODE=issued`와 접속을 허용할 주소 세 곳을 적는다. 앱이 복호화한 주소와 일치해야 연결한다. 계정과 비밀번호는 옮겨 적지 않는다. 앱은 시작할 때 읽은 응답 하나에서 접속 정보와 주문 XML을 가져온다. 응답을 교체했으면 앱을 다시 시작한다.

| 변수 | 값 |
| --- | --- |
| `ORDER_EAI_ORDERS_TARGET` | 주문 DB의 `호스트:포트:SID` 또는 `호스트:포트/서비스명` |
| `ORDER_EAI_SHIPPING_TARGET` | 배송 DB 주소. 주문 DB와 같은 형식 |
| `ORDER_EAI_FTP_TARGET` | FTP 서버의 `호스트:포트` |
| `ORDER_EAI_APPLICANT_NAME` | FTP 파일명에 쓸 한글 이름 |
| `ORDER_EAI_APPLICANT_PHONE` | 발급 때 쓴 전화번호. 하이픈도 그대로 적는다. |

`./start`는 이름과 전화번호 중 빠진 값만 묻는다. 터미널에 입력한 값은 저장하지 않는다. `.env.local`에 적은 값은 평문으로 남으므로 공유하지 않는다. FTP는 평문으로 전송하므로 허용된 네트워크에서만 사용한다.

발급 응답이 있으면 `.env.local`에 `ORDER_EAI_MODE`를 지정한다. 생략하면 `./start`가 중단된다. 이때도 `./start check`로 전화번호를 입력해 복호화와 XML 형식은 확인할 수 있다. 주소는 표시하지 않는다.

## Oracle에서 당일 주문과 배송 확인하기

DB 조회 권한이 있다면 Oracle 클라이언트에서 발급받은 대상의 SID 또는 서비스명을 선택한다. 발급 응답의 `ID`와 `PASSWORD`는 암호화되어 있어 그대로 로그인할 수 없다. `./start check`는 설정만 검증하며 계정 정보를 출력하지 않는다.

DBeaver에서 각 연결에 맞는 SQL 파일을 열고 실행한다. `:applicant_key`에는 본인의 `APPLICANT_KEY`를 입력한다. `ORDER_TB.NAME`은 주문 고객 이름이다.

| 연결 | 실행할 SQL | 확인할 내용 |
| --- | --- | --- |
| 주문 DB | [today-orders.sql](../scripts/today-orders.sql) | 오늘 저장한 주문번호, 상품번호, 상태, 접수 시각 |
| 배송 DB | [today-shipments.sql](../scripts/today-shipments.sql) | 오늘 배송 DB에 반영한 주문번호, 배송번호, 상품번호, 반영 시각 |

각 DB의 오늘 0시부터 내일 0시 직전까지 조회한다. 주문을 어제 접수하고 오늘 배송 DB에 반영했다면 오늘 배송 목록에만 나온다. 같은 요청을 재전송해도 기존 행의 생성 시각은 바뀌지 않는다.

회계 CSV에는 이전 주문과 배송 보류 건도 포함한다. 아래 쿼리로 누적 건수를 확인할 수 있다.

```sql
SELECT STATUS, COUNT(*) AS ORDER_COUNT
FROM ORDER_TB
WHERE APPLICANT_KEY = :applicant_key
GROUP BY STATUS;
```

```sql
SELECT COUNT(*) AS SHIPMENT_COUNT
FROM SHIPMENT_TB
WHERE APPLICANT_KEY = :applicant_key;
```

## 주문 오류

요청 한 건을 찾을 때는 응답 헤더의 `X-Trace-Id`로 `api`와 `order` 로그를 검색한다. 상품별 저장 결과에는 주문 접수번호(`receipt`)가 남는다. 이 번호로 `shipment` 로그에서 배송 결과를 찾는다. 회계 파일은 회계 접수번호로 `export` 로그를 확인한다.

경고가 있으면 `batch.issues[].message`에서 원인을 확인한다. `batch.rows[].itemIndex`와 `batch.issues[].index`는 해당 XML 태그를 1부터 센 순번이다.

`400 INVALID`로 주문을 거절하면 저장한 행이 없다. 필드 오류는 응답과 같은 추적 ID의 로그에 처음 발견한 위치와 원인을 남긴다. 예를 들어 `ITEM 3번의 ITEM_NAME 값이 100자를 초과했습니다.`라고 나오면 세 번째 상품의 이름을 확인한다. 입력값은 표시하지 않는다.

`MISSING_HEADER`는 이번 XML에서 해당 고객 ID의 `HEADER`를 찾지 못했다는 뜻이다. 상품 순번으로 `batch.rows`에서 주문번호를 찾고 상태를 조회한다. 접수 시점부터 `BLOCKED`인 주문은 배송 작업이 읽지 않는다. 배송을 재개하려면 담당자가 이름과 주소를 확인한 뒤 기존 주문을 보완하고 상태를 `PENDING`으로 바꿔야 한다. 앱이 자동으로 주소를 채우거나 보류를 해제하지 않는다. 보완 후에는 원본과 DB 내용이 달라지므로 원본 재전송 대신 기존 주문번호로 배송 상태를 조회한다.

`batch.failure`는 요청 전체의 저장 오류다. DB가 실패한 행을 알려주면 `batch.rows`에 해당 순번과 원인을 표시한다. `ROLLED_BACK`은 이번 트랜잭션에서 저장이 취소된 상품이고, `NOT_PROCESSED`는 처리하지 못한 상품이다.

| HTTP | 주요 오류 | 확인할 사항 |
| --- | --- | --- |
| 409 | `CONFLICT` | 같은 키로 다른 파일을 보냈거나 저장된 주문이 원본과 다르다. 먼저 기존 주문을 확인한다. |
| 409 | `ORDER_NUMBERS_EXHAUSTED` | 신규 주문 전체에 배정할 번호가 부족해 한 건도 추가하지 않았다. |
| 409 | `ORDER_HISTORY_MISSING` | 배정 기록에 있는 확정 주문이 DB에 없다. 주문 DB와 `local/run/numbers/`의 복구 시점을 확인한다. |
| 503 | `ORDER_NUMBERS_UNAVAILABLE` | 먼저 `batch.rows`에서 저장된 주문을 확인한다. 번호 기록 폴더의 권한과 디스크 상태를 복구한 뒤 같은 키와 내용으로 재시도한다. |
| 422 | `FIELD_TOO_LONG` | Oracle 컬럼의 바이트 한도를 넘었다. 표시된 상품을 확인하고 순번이 없으면 파일 전체를 점검한다. 저장된 주문이 없고 롤백을 확인했다면 수정한 XML은 새 키로 보낸다. |
| 503 | `ORDER_COMMIT_UNKNOWN` | 커밋 결과가 불분명하다. `savedItems`는 확인된 수량만 표시한다. 같은 키와 원본 XML로 재시도한다. |
| 503 | `ORDER_ACCEPT_ERROR`, `ORDER_REPLAY_LOOKUP` | 같은 키와 내용으로 재시도한다. 연결을 얻지 못하면 새 번호를 반납하고, 저장 여부가 불분명하면 번호를 유지한다. |

앱은 XML 요청별 번호 기록만 사용한다. 상품별 기록만 남아 있으면 중복 접수를 막기 위해 시작을 중단한다. `local/run/numbers/`를 지우면 DB만으로는 재전송을 구분할 수 없다. 기존 주문과 대조하기 전에 새 키로 다시 보내지 않는다.

주문 조회에서 `404 ORDER_NOT_FOUND`는 해당 주문번호가 없다는 뜻이다. `200 UNKNOWN`은 주문은 있지만 배송 상태가 비어 있거나 앱에서 해석할 수 없는 경우다. 이때는 주문을 다시 보내지 말고 접수번호로 DB의 상태값을 확인한다. `404 ROUTE_NOT_FOUND`라면 요청 경로를 확인한다.

배송 보류 시 상품번호·주소 누락, 주문번호 형식, 기존 배송과의 불일치를 확인한다. 주문 확인(`ORDER_READ`), 배송 저장(`SHIPMENT_WRITE`), 상태 갱신(`ORDER_STATUS`) 중 DB 연결이 끊기면 다음 주기에 재시도한다.

## 회계 파일 전송

전송 성공 응답의 `reportAction`은 이번 호출에서 수행한 작업을 나타낸다.

| 응답 | reportAction | 처리 결과 |
| --- | --- | --- |
| `201 SENT` | `GENERATED` | 주문 DB를 조회해 새 CSV를 만들고 보냈다. |
| `201 SENT` | `RETRIED` | 처음 만든 CSV를 보냈다. 그 뒤에 접수한 주문은 포함되지 않는다. |
| `200 SENT` | `REPLAYED` | 이전 전송 결과만 반환했다. 파일을 다시 보내지 않았다. |

| 오류 또는 미확정 응답 | 의미와 조치 |
| --- | --- |
| `503 READY`, `503 EXPORT_BUSY` | FTP가 업로드 전에 거절했거나 전송 준비에 실패했다. `EXPORT_BUSY`는 회계 요청 두 건을 처리 중이라는 뜻이다. 같은 키로 재시도한다. |
| `202 SENDING`, `409 UNCERTAIN` | 접수번호로 FTP 목록과 `local/run/exports/`의 전송 기록을 대조한다. |
| `503 JOURNAL_UNAVAILABLE` | 전송 기록을 읽거나 저장할 수 없거나 CSV 검증에 실패했다. 기록을 지우지 말고 권한과 파일 상태를 확인한다. |
| `503 REPORT_QUERY_FAILED` | 주문 조회에 실패했다. 주문 DB 연결을 확인한 뒤 같은 키로 재시도한다. |
| `422 INVALID_REPORT_ROW` | `INVALID_ROW` 로그의 주문 접수번호로 주문번호·상품번호·가격을 확인한다. |

전송에 실패하면 로그에서 `export` 뒤에 같은 접수번호가 있는 줄을 찾는다. 예를 들어 `FTP_LIST_FAILED`는 전송 **전** 목록 조회 실패다. 권한을 확인하고 같은 키로 재시도한다. `FTP_ACK_FAILED`와 `FTP_VERIFY_FAILED`는 파일이 이미 올라갔을 수 있으므로 재전송 전에 서버에서 접수번호를 찾는다.

재시도할 때는 접수번호와 `snapshot.csv`로 계산한 값이 `snapshot.sha256`과 일치해야 한다. 파일이 손상됐거나 다른 요청의 파일이 섞이면 전송을 멈춘다.

전송 상태에 접수번호가 없거나 다른 요청의 번호가 적혀 있으면 전송을 중단한다. 원본 기록을 복구할 수 없으면 FTP 목록과 대조한다. 기록을 지우거나 검증값을 직접 만들지 않는다.

같은 주문 DB와 `APPLICANT_KEY`로는 앱을 하나만 실행한다. 서버를 옮길 때는 앱을 종료하고 `local/run/`도 함께 옮긴다. 기록을 삭제하거나 접속 대상·계정·파일명에 쓰는 이름을 바꾸면 같은 키로도 파일이 다시 전송될 수 있다.

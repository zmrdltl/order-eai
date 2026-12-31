# Order EAI

주문 XML을 받아 상품별로 주문을 저장한다. 앱은 대기 중인 주문을 주기적으로 배송 DB에 기록하고, 회계팀이 요청하면 주문 목록을 CSV로 만들어 FTP에 올린다.

## 아키텍처

![Postman에서 쇼핑몰과 회계팀의 요청을 보낸다. 같은 PC에서 실행한 Java 앱이 주문 DB, 배송 DB, FTP에 연결한다.](docs/architecture.svg)

## 실행

macOS 또는 Linux에서 [JDK 17](docs/settings.md#처음-설정할-때)과 Python 3.10 이상이 필요하다. Gradle은 자동으로 내려받는다.

```sh
./start
```

| 실행 환경 | 주문·배송 저장소 | 회계 파일 |
| --- | --- | --- |
| [발급 정보 사용](docs/settings.md#외부-oracle과-ftp) (`issued`) | 외부 Oracle | FTP에 업로드 |
| 저장소를 복제한 직후(`embedded`) | 내장 H2 | `local/run/outbox/`에 저장 |

**앱을 시작하면 대기 주문을 바로 처리한다.** 접속 전에 발급 정보만 확인하려면 `./start check`를 쓴다. 개인 설정은 Git에 포함되지 않는다.

## API

터미널의 `Listening on` 뒤에 표시된 주소가 `BASE_URL`이다. [Postman](docs/settings.md#postman으로-확인하기)이나 curl에서 이 주소로 요청한다. 앱을 종료할 때는 `Ctrl+C`를 누른다.

| 요청 | 결과 확인 |
| --- | --- |
| `POST /orders` | XML을 보내고 `batch.rows[]`에서 상품별 주문번호(`orderId`)를 확인한다. |
| `GET /orders/{orderId}` | `PENDING`이면 잠시 후 다시 조회한다. `SENT`는 배송 DB 반영 완료, `BLOCKED`는 처리 보류를 뜻한다. |
| `POST /exports` | 본문 없이 요청한다. `201 SENT`는 새 파일을 보냈다는 뜻이다. `200 SENT`이면 다시 보내지 않고 기존 결과를 반환한다. |

주문 응답의 `batch`에는 이번 요청에서 처리한 상품과 누락된 항목이 담긴다. 고객과 상품은 요청을 받을 때 연결한다. 배송 작업은 DB에 저장된 대기 주문만 읽는다.

두 POST 요청에는 `Idempotency-Key`가 필요하다. 헤더 값은 최대 64자로, 영문, 숫자, 밑줄, 하이픈을 쓸 수 있다. **새 주문과 새 회계 파일에는 새 키를 쓴다.** 응답을 받지 못하면 같은 키와 내용으로 재시도한다.

### 내장 DB에서 예제 실행

터미널에 `내장 DB로 실행합니다`가 표시되면 다른 터미널에서 프로젝트 폴더를 열고 `BASE_URL`을 앱이 출력한 주소로 바꾼다.

```sh
BASE_URL=http://127.0.0.1:18080
curl -i -H 'Content-Type: application/xml' -H 'Idempotency-Key: cart-01' \
  --data-binary @scripts/orders.xml "$BASE_URL/orders"
curl -i "$BASE_URL/orders/A000"
curl -i -X POST -H 'Idempotency-Key: closing-01' "$BASE_URL/exports"
```

처음 실행하면 [예제 XML](scripts/orders.xml)의 두 상품에 `A000`, `A001`이 배정된다. 기존 주문이 있으면 `A000` 대신 접수 응답에서 받은 주문번호를 쓴다.

## 코드 읽는 순서

[Main](src/main/java/eai/Main.java)이 HTTP 서버를 시작하고 배송 작업을 예약한다.

| 시작점 | 처리 흐름 |
| --- | --- |
| 주문 접수 | [OrderController](src/main/java/eai/controller/OrderController.java) → [OrderXmlParser](src/main/java/eai/parser/OrderXmlParser.java) → [OrderMatcher](src/main/java/eai/parser/OrderMatcher.java) → [OrderService](src/main/java/eai/service/order/OrderService.java) → [OrderRepository](src/main/java/eai/repository/OrderRepository.java) |
| 주기 배송 | [ShipmentSyncJob](src/main/java/eai/job/ShipmentSyncJob.java)이 대기 주문을 읽고 [ShipmentRepository](src/main/java/eai/repository/ShipmentRepository.java)에 배송을 저장한 뒤 주문 상태를 갱신한다. |
| 회계 요청 | [ExportService](src/main/java/eai/service/export/ExportService.java)가 [ReportCsv](src/main/java/eai/service/export/ReportCsv.java)로 목록을 만들고 [Upload](src/main/java/eai/service/export/Upload.java)로 전송한다. |

[ParsedOrders](src/main/java/eai/dto/ParsedOrders.java)는 고객과 상품을 연결한 결과다. 주문번호를 배정한 상품 하나가 [Order](src/main/java/eai/model/Order.java) 한 건이 된다. [ApiResponse](src/main/java/eai/dto/ApiResponse.java)는 상품별 저장 결과(`OrderResult`)를 `batch` 필드에 담아 반환한다.

## 주문 XML

`HEADER`와 `ITEM`을 나열하거나 전체를 `<orders>`로 감싼다. 두 요소의 `USER_ID`가 같으면 해당 고객의 주문으로 저장한다.

| 요소 | 필수 필드 | 한 요청 안에서 중복할 수 없는 값 |
| --- | --- | --- |
| `HEADER` | `USER_ID`, `NAME`, `ADDRESS` | `USER_ID` |
| `ITEM` | `USER_ID`, `ITEM_ID`, `ITEM_NAME`, `PRICE` | `USER_ID`와 `ITEM_ID`의 조합 |

- 본문은 최대 16 KiB다. 기본 인코딩은 UTF-8이다. EUC-KR 파일은 `Content-Type: application/xml; charset=EUC-KR`로 보낸다.
- 각 필드는 비워 둘 수 없으며 최대 100자다. `USER_ID`와 `ITEM_ID`는 영문이나 숫자로 시작하고 이후에는 밑줄과 하이픈도 허용한다. `PRICE`는 양의 정수이며 앞자리 0을 그대로 저장한다.
- 필드 누락·중복, 형식 오류, XML 선언과 HTTP 인코딩 불일치가 있으면 전체 요청을 거절한다. DTD와 외부 엔티티는 허용하지 않는다.

고객과 상품이 일부만 연결되면 `PARTIAL`, 하나도 연결되지 않으면 `422 INCOMPLETE`를 반환한다. `batch.issues`에 고객이 없는 상품(`MISSING_HEADER`)과 상품이 없는 고객(`UNUSED_HEADER`)을 표시한다. 각각의 건수는 `unmatchedItems`, `unusedHeaders`다.

## 번호 배정과 재전송

XML에는 주문번호가 없다. 앱은 `A000`부터 `Z999`까지 빈 번호를 순서대로 배정한다. DB에 저장하기 전 `local/run/numbers/`에 주문번호와 요청 키·고객 ID·상품번호의 해시를 기록한다. 앱을 재시작해도 이 기록으로 같은 주문을 찾는다.

상품별 결과는 신규 주문이면 `CREATED`, 이전과 같으면 `REPLAY`다. 오류 없이 처리한 주문 중 신규가 있으면 HTTP 201, 모두 재전송이면 200을 반환한다. 같은 키·고객·상품으로 가격이나 주소를 바꿔 보내면 `CONFLICT`로 표시하고 원본을 유지한다.

상품별로 커밋하므로 [처리 중 오류](docs/settings.md#주문-오류)가 나도 앞서 저장한 주문은 남는다. 확정된 주문이 DB에서 사라지면 같은 키로 요청해도 주문을 다시 만들지 않는다.

## 주문과 배송

| 테이블 | 기본키 | 나머지 컬럼 |
| --- | --- | --- |
| [ORDER_TB](src/main/resources/orders.sql) | `ORDER_ID`, `APPLICANT_KEY` | `USER_ID`, `ITEM_ID`, `NAME`, `ADDRESS`, `ITEM_NAME`, `PRICE`, `STATUS` |
| [SHIPMENT_TB](src/main/resources/shipments.sql) | `SHIPMENT_ID`, `APPLICANT_KEY` | `ORDER_ID`, `ITEM_ID`, `ADDRESS` |

모든 컬럼은 `VARCHAR2(100)`이며 기본키 외에는 NULL을 허용한다. 두 테이블이 같은 Oracle에 있어도 연결 풀과 트랜잭션은 분리한다.

1. 앱은 `PENDING` 주문을 100건씩 읽는다. 한 차례 처리를 마치면 기본 2초 뒤에 새로 조회한다.
2. 배송 직전에 대기 주문 한 건을 잠그고 최신 주소와 상품번호를 읽는다. 이미 잠긴 주문은 다음 순회에서 확인한다.
3. 배송 DB에서 먼저 커밋한다. 이어서 주문 상태를 `SENT`로 바꾸고 주문 DB에서 커밋해 잠금을 푼다.
4. 배송을 저장한 직후 앱이 멈추면 재시작할 때 기존 배송의 주문번호·상품번호·주소를 대조한다. 모두 일치하면 주문 상태만 갱신하고, 다르면 `BLOCKED`로 보류한다.

중복 저장을 막기 위해 주문번호와 배송번호에 같은 값을 쓴다. 다른 시스템이 같은 주문에 다른 배송번호를 부여하면 배송 기본키만으로는 중복을 막을 수 없다.

## 회계 파일

`POST /exports`는 같은 `APPLICANT_KEY`에 속한 모든 주문을 주문번호순으로 조회한다. UTF-8 CSV에 회계 접수번호, 주문번호, 상품번호, 가격을 담는다. 같은 요청을 재시도할 때는 처음 만든 파일을 쓴다.

FTP 목록에 같은 접수번호가 없으면 한글 이름·접수번호·UUID로 새 파일명을 만들어 올린 뒤 목록에서 확인한다. 같은 번호가 이미 있거나 [전송 결과가 불분명하면](docs/settings.md#회계-파일-전송) 자동으로 다시 보내지 않는다.

## 테스트

| 명령 | 실행 범위 |
| --- | --- |
| `./gradlew test` | Docker 없이 기본 테스트 실행 |
| `./gradlew verifyAll` | 빌드, 정적 분석, 기본·부하 테스트, 로컬 Oracle·FTP 통합 테스트 |

전체 검증에는 로컬 Docker와 pip가 필요하다. 테스트는 합성 데이터를 사용하며 개인 설정과 발급 정보는 읽지 않는다.

[실행 설정과 오류 확인](docs/settings.md) · [통합 테스트와 성능 측정](docs/performance.md) · [브랜치와 커밋 규칙](AGENTS.md)

package eai.service.export;

import static org.junit.jupiter.api.Assertions.*;

import eai.model.Order;
import eai.model.Receipt;
import eai.parser.AccessResponseParser;
import eai.repository.OrderRepository;
import eai.service.order.OrderTestSupport;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.Serial;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class ExportServiceTest extends OrderTestSupport {
    @TempDir
    Path journal;

    @Test
    void corruptStateStopsUploadAndPreservesEvidence() throws Exception {
        var exports = new ExportService(orders, journal, (id, bytes) -> fail("unexpected upload"));
        var state =
                Files.createDirectories(journal.resolve(exports.receipt("one"))).resolve("state");
        Files.writeString(state, "SEN");
        assertThrows(java.io.UncheckedIOException.class, () -> exports.request("one"));
        assertEquals("SEN", Files.readString(state));
    }

    @Test
    void noResendWhenStateFileIsMissing() throws Exception {
        var sent = new ExportService(orders, journal, (id, bytes) -> Upload.Outcome.SENT).request("one");
        Files.delete(journal.resolve(sent.receipt()).resolve("state"));
        var restarted = new ExportService(orders, journal, (id, bytes) -> fail("unexpected duplicate"));
        assertThrows(java.io.UncheckedIOException.class, () -> restarted.request("one"));
    }

    @Test
    void reportKeepsLeadingZerosAndRejectsControlCharacters() throws Exception {
        seed(new Order("A001", null, "I1", null, null, null, "001200"));
        var exports = new ExportService(orders, journal, (id, bytes) -> {
            assertTrue(new String(bytes, StandardCharsets.UTF_8).endsWith(",A001,I1,001200\r\n"));
            return Upload.Outcome.SENT;
        });
        assertEquals(ExportJournal.State.SENT, exports.request("one").state());
        seed(new Order("B001", null, "I2", null, null, null, "1\n2"));
        assertThrows(ReportCsv.InvalidRow.class, () -> exports.request("two"));
    }

    @Test
    void escapesFormulaPrefixesWithoutChangingSignedNumbers() throws Exception {
        seed(new Order("A001", null, "@SKU", null, null, null, "-12.50"));
        seed(new Order("A002", null, "－세트", null, null, null, "+002"));
        seed(new Order("A003", null, "-\"B\"", null, null, null, "＝1+1"));
        var exports = new ExportService(orders, journal, (id, bytes) -> {
            String csv = new String(bytes, StandardCharsets.UTF_8);
            assertTrue(csv.contains(",A001,\"\t@SKU\",-12.50\r\n"));
            assertTrue(csv.contains(",A002,\"\t－세트\",+002\r\n"));
            assertTrue(csv.contains(",A003,\"\t-\"\"B\"\"\",\"\t＝1+1\"\r\n"));
            return Upload.Outcome.SENT;
        });
        assertEquals(ExportJournal.State.SENT, exports.request("prefix").state());
    }

    @Test
    void quotesFieldsAndPreservesPriceText() throws Exception {
        seed(new Order("A001", null, "한정/판,\"A\"", null, null, null, "1,200.00"));
        var exports = new ExportService(orders, journal, (id, bytes) -> {
            assertTrue(new String(bytes, StandardCharsets.UTF_8).endsWith(",A001,\"한정/판,\"\"A\"\"\",\"1,200.00\"\r\n"));
            return Upload.Outcome.SENT;
        });
        assertEquals(ExportJournal.State.SENT, exports.request("export").state());
    }

    @Test
    void concurrentRequestsClaimExactlyOneUpload() throws Exception {
        seed(sample("A001", 1));
        var attempts = new AtomicInteger();
        Upload upload = (id, csv) -> {
            attempts.incrementAndGet();
            return Upload.Outcome.SENT;
        };
        var responses = race(24, i -> new ExportService(orders, journal, upload).request("request-1"));
        assertEquals(1, attempts.get());
        assertEquals(
                1,
                responses.stream()
                        .filter(r -> r.action() == ExportService.Action.GENERATED)
                        .count());
        assertEquals(
                1, responses.stream().map(ExportService.Job::receipt).distinct().count());
        assertEquals(
                ExportJournal.State.SENT,
                new ExportService(orders, journal, upload).request("request-1").state());
    }

    @Test
    void restartAfterSnapshotWriteUsesOriginalBytesOnce() throws Exception {
        var attempts = new AtomicInteger();
        var exports = new ExportService(orders, journal, (id, bytes) -> {
            attempts.incrementAndGet();
            assertArrayEquals(Files.readAllBytes(journal.resolve(id).resolve("snapshot.csv")), bytes);
            assertFalse(new String(bytes, StandardCharsets.UTF_8).contains("A002"));
            return Upload.Outcome.SENT;
        });
        var receipt = exports.receipt("closing");
        Path dir = Files.createDirectories(journal.resolve(receipt));
        String original = "report_id,order_id,item_id,price\r\n" + receipt + ",A001,SKU42,1\r\n";
        ExportJournal.locked(journal, receipt, entry -> {
            entry.writeState(ExportJournal.State.PREPARING);
            entry.writeSnapshot(original.getBytes(StandardCharsets.UTF_8));
            return null;
        });
        seed(sample("A002", 2));

        assertEquals(ExportService.Action.RETRIED, exports.request("closing").action());
        assertEquals(ExportService.Action.REPLAYED, exports.request("closing").action());
        assertEquals(original, Files.readString(dir.resolve("snapshot.csv")));
        assertEquals(1, attempts.get());
    }

    @ParameterizedTest
    @CsvSource({"READY, truncate", "READY, edit", "PREPARING, edit", "READY, missing", "PREPARING, missing"})
    void unverifiedSnapshotNeverReachesUpload(String state, String damage) throws Exception {
        seed(sample("A001", 1));
        var job = new ExportService(orders, journal, (id, bytes) -> Upload.Outcome.NOT_STARTED).request("retry");
        var directory = journal.resolve(job.receipt());
        var file = directory.resolve("snapshot.csv");
        var checksum = directory.resolve("snapshot.sha256");
        ExportJournal.locked(journal, job.receipt(), entry -> {
            entry.writeState(ExportJournal.State.valueOf(state));
            return null;
        });
        var originalState = Files.readString(directory.resolve("state"));
        switch (damage) {
            case "truncate" -> Files.write(file, new byte[0]);
            case "edit" -> {
                var data = Files.readAllBytes(file);
                data[data.length - 3] = '2';
                Files.write(file, data);
            }
            case "missing" -> Files.delete(checksum);
            default -> fail();
        }
        var damaged = Files.readAllBytes(file);
        var retry = new ExportService(orders, journal, (id, bytes) -> fail("unexpected upload"));
        assertThrows(java.io.UncheckedIOException.class, () -> retry.request("retry"));
        assertEquals(originalState, Files.readString(directory.resolve("state")));
        assertArrayEquals(damaged, Files.readAllBytes(file));
        assertEquals(!damage.equals("missing"), Files.exists(checksum));
    }

    @ParameterizedTest
    @EnumSource(ExportJournal.State.class)
    void stateWithoutReceiptNeverTriggersUpload(ExportJournal.State state) throws Exception {
        var exports = new ExportService(orders, journal, (id, bytes) -> fail("unexpected upload"));
        var receipt = exports.receipt("existing");
        var dir = Files.createDirectories(journal.resolve(receipt));
        Files.writeString(dir.resolve("state"), state.name());
        byte[] original = ReportCsv.create(orders, receipt, ignored -> {});
        Files.write(dir.resolve("snapshot.csv"), original);
        assertThrows(java.io.UncheckedIOException.class, () -> exports.request("existing"));
        assertEquals(state.name(), Files.readString(dir.resolve("state")));
        assertArrayEquals(original, Files.readAllBytes(dir.resolve("snapshot.csv")));
        assertFalse(Files.exists(dir.resolve("snapshot.sha256")));
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void movingBothFilesCannotChangeTheReportOwner(boolean includeOrder) throws Exception {
        if (includeOrder) {
            seed(sample("A001", 1));
        }
        var exports = new ExportService(orders, journal, (id, bytes) -> Upload.Outcome.NOT_STARTED);
        var from = journal.resolve(exports.request("one").receipt());
        seed(sample("A002", 2));
        var to = journal.resolve(exports.request("two").receipt());
        for (var file : java.util.List.of("snapshot.csv", "snapshot.sha256")) {
            Files.write(to.resolve(file), Files.readAllBytes(from.resolve(file)));
        }
        var retry = new ExportService(orders, journal, (id, bytes) -> fail("unexpected upload"));
        assertThrows(java.io.UncheckedIOException.class, () -> retry.request("two"));
    }

    @Test
    void newRowsCannotChangeARetryAfterFailedLogin() throws Exception {
        seed(sample("B001", 2));
        seed(sample("A001", 1));
        new OrderRepository(orders.db(), "other").insertAll(java.util.List.of(sample("C001", 4)));
        var initial = new AtomicReference<byte[]>();
        var job = new ExportService(orders, journal, (id, csv) -> {
                    assertEquals(
                            id + "\nSENDING",
                            Files.readString(journal.resolve(id).resolve("state")));
                    initial.set(csv);
                    return Upload.Outcome.NOT_STARTED;
                })
                .request("same");
        assertEquals(ExportJournal.State.READY, job.state());
        assertEquals(
                job.receipt() + "\nREADY",
                Files.readString(journal.resolve(job.receipt()).resolve("state")));
        seed(sample("A002", 3));
        var retry = new ExportService(orders, journal, (id, csv) -> {
                    assertEquals(job.receipt(), id);
                    assertArrayEquals(initial.get(), csv);
                    assertEquals(
                            "report_id,order_id,item_id,price\r\n" + id + ",A001,SKU42,1\r\n" + id
                                    + ",B001,SKU42,2\r\n",
                            new String(csv, StandardCharsets.UTF_8));
                    return Upload.Outcome.SENT;
                })
                .request("same");
        assertEquals(ExportJournal.State.SENT, retry.state());
        assertEquals(ExportService.Action.RETRIED, retry.action());
    }

    @ParameterizedTest
    @CsvSource({"0, CONNECT", "1, LOGIN", "2, LOGIN", "3, TYPE", "4, DIRECTORY"})
    @org.junit.jupiter.api.Timeout(10)
    void ftpSetupFailureLogsOnlyReceiptAndStage(int rejectAt, String stage) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try (var control = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            control.setSoTimeout(3000);
            var endpoint = new AccessResponseParser.Endpoint(
                    "127.0.0.1", control.getLocalPort(), "demo", "secret", "", false, "private/");
            var log = new AtomicReference<String>();
            var ftp = Upload.ftp(endpoint, "테스트", Duration.ofSeconds(3), log::set);
            String receipt = "a".repeat(64);
            var pending = worker.submit(() -> ftp.send(receipt, new byte[0]));
            try (var connection = control.accept()) {
                connection.setSoTimeout(3000);
                var commands =
                        new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
                var replies = new PrintWriter(connection.getOutputStream(), true, StandardCharsets.UTF_8);
                String[] success = {"220 Ready", "331 Password", "230 OK", "200 OK"};
                for (int i = 0; i < rejectAt; i++) {
                    replies.print(success[i] + "\r\n");
                    replies.flush();
                    assertNotNull(commands.readLine());
                }
                replies.print("530 secret demo private/\r\n");
                replies.flush();
                assertEquals(Upload.Outcome.NOT_STARTED, pending.get(4, TimeUnit.SECONDS));
                assertTrue(log.get().startsWith("export " + receipt + " FTP_" + stage + "_FAILED "));
                assertFalse(log.get().matches(".*(127[.]0|secret|demo|private|테스트).*"));
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(10)
    void receiverStopsReadingDuringUpload() throws Exception {
        var local = InetAddress.getByName("127.0.0.1");
        var worker = Executors.newSingleThreadExecutor();
        try (var control = new ServerSocket(0, 1, local);
                var data = new ServerSocket(0, 1, local)) {
            control.setSoTimeout(3000);
            data.setSoTimeout(3000);
            data.setReceiveBufferSize(4096);
            var endpoint = new AccessResponseParser.Endpoint(
                    "127.0.0.1", control.getLocalPort(), "demo", "test", "", false, "reports/out/");
            var log = new AtomicReference<String>();
            var ftp = Upload.ftp(endpoint, "테스트", Duration.ofSeconds(1), log::set);
            var attempts = new AtomicInteger();
            var exports = new ExportService(orders, journal, (id, csv) -> {
                attempts.incrementAndGet();
                return ftp.send(id, new byte[8 * 1024 * 1024]);
            });
            var pending = worker.submit(() -> exports.request("slow"));
            try (var connection = control.accept()) {
                connection.setSoTimeout(3000);
                var commands =
                        new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
                var replies = new PrintWriter(connection.getOutputStream(), true, StandardCharsets.UTF_8);
                replies.print("220 Ready\r\n");
                replies.flush();
                int port = data.getLocalPort();
                while (true) {
                    var line = commands.readLine();
                    if (line == null) {
                        fail("업로드 요청 전에 FTP 연결이 종료됐습니다.");
                        return;
                    }
                    var command = line.split(" ", 2)[0];
                    String response = switch (command) {
                        case "USER" -> "331 Password";
                        case "PASS" -> "230 OK";
                        case "TYPE" -> "200 OK";
                        case "CWD" -> "250 Changed";
                        case "PASV" -> "227 Passive (127,0,0,1," + port / 256 + "," + port % 256 + ")";
                        case "NLST", "STOR" -> "150 Ready";
                        default -> throw new AssertionError(command);
                    };
                    replies.print(response + "\r\n");
                    replies.flush();
                    if (command.equals("NLST")) {
                        data.accept().close();
                        replies.print("226 OK\r\n");
                        replies.flush();
                    } else if (command.equals("STOR")) {
                        try (var stalled = data.accept()) {
                            // 서버는 양쪽 연결을 유지하되 파일을 읽지 않는다.
                            assertTrue(stalled.isConnected());
                            assertEquals(
                                    ExportJournal.State.UNCERTAIN,
                                    pending.get(4, TimeUnit.SECONDS).state());
                            assertEquals(
                                    ExportJournal.State.UNCERTAIN,
                                    exports.request("slow").state());
                            assertEquals(1, attempts.get());
                            assertTrue(
                                    log.get().startsWith("export " + exports.receipt("slow") + " FTP_WRITE_FAILED "));
                            return;
                        }
                    }
                }
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void lostReplyNeverTriggersBlindReupload() throws Exception {
        var attempts = new AtomicInteger();
        Upload upload = (id, csv) -> {
            attempts.incrementAndGet();
            throw new IOException();
        };
        assertEquals(
                ExportJournal.State.UNCERTAIN,
                new ExportService(orders, journal, upload).request("job").state());
        assertEquals(
                ExportJournal.State.UNCERTAIN,
                new ExportService(orders, journal, upload).request("job").state());
        assertEquals(1, attempts.get());
    }

    private static final class Crash extends Error {
        @Serial
        private static final long serialVersionUID = 1L;
    }

    @Test
    void abruptStopLeavesDurableSendingClaim() throws Exception {
        assertThrows(
                Crash.class,
                () -> new ExportService(orders, journal, (id, csv) -> {
                            throw new Crash();
                        })
                        .request("job"));
        var restarted = new ExportService(orders, journal, (id, csv) -> fail("unexpected duplicate"));
        assertEquals(ExportJournal.State.SENDING, restarted.request("job").state());
    }

    @Test
    void directoryNeverReplacesAFile(@TempDir Path temp) throws Exception {
        var upload = Upload.directory(temp);
        assertEquals(Upload.Outcome.SENT, upload.send("report", new byte[] {1}));
        assertThrows(IOException.class, () -> upload.send("report", new byte[] {2}));
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(temp.resolve("report.csv")));
    }

    @Test
    void emptyReportAndSeparateApplicants(@TempDir Path temp) throws Exception {
        var upload = Upload.directory(temp);
        var report = new ExportService(orders, journal, upload).request("key");
        var another = new ExportService(new OrderRepository(orders.db(), "other"), journal, upload).request("key");
        assertNotEquals(report.receipt(), another.receipt());
        assertEquals("report_id,order_id,item_id,price\r\n", Files.readString(temp.resolve(report.receipt() + ".csv")));
    }

    @Test
    void doNotRebuildAMissingSnapshotForAnExistingRequest() throws Exception {
        var exports = new ExportService(orders, journal, (id, bytes) -> Upload.Outcome.NOT_STARTED);
        var job = exports.request("once");
        Files.delete(journal.resolve(job.receipt()).resolve("snapshot.csv"));
        seed(sample("B001", 9));
        assertThrows(java.io.UncheckedIOException.class, () -> exports.request("once"));
    }

    @Test
    void sourceAndDestinationSeparateRequests() throws Exception {
        var attempts = new AtomicInteger();
        Upload upload = (id, csv) -> {
            attempts.incrementAndGet();
            return Upload.Outcome.SENT;
        };
        var first =
                new ExportService(orders, journal, upload, Receipt.of("environment", "embedded", "directory"), s -> {});
        var second =
                new ExportService(orders, journal, upload, Receipt.of("environment", "oracle", "directory"), s -> {});
        var third = new ExportService(orders, journal, upload, Receipt.of("environment", "oracle", "ftp"), s -> {});
        first.request("same");
        second.request("same");
        third.request("same");
        second.request("same");
        assertEquals(3, attempts.get());
    }

    @Test
    void invalidKeyRejectedBeforeUpload() {
        var exports = new ExportService(orders, journal, (id, bytes) -> fail());
        assertThrows(IllegalArgumentException.class, () -> exports.request("../test"));
        assertThrows(IllegalArgumentException.class, () -> exports.request("a".repeat(256)));
    }
}

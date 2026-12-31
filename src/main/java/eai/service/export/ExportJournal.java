package eai.service.export;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.stream.Stream;

public final class ExportJournal {
    public enum State {
        PREPARING,
        READY,
        SENDING,
        SENT,
        UNCERTAIN
    }

    @FunctionalInterface
    interface Work<T> {
        T run(ExportJournal journal) throws IOException, SQLException;
    }

    private static final Object[] LOCKS = Stream.generate(Object::new).limit(64).toArray();
    private final String receipt;
    private final Path state;
    private final Path snapshot;
    private final Path checksum;

    private ExportJournal(Path directory, String receipt) {
        this.receipt = receipt;
        state = directory.resolve("state");
        snapshot = directory.resolve("snapshot.csv");
        checksum = directory.resolve("snapshot.sha256");
    }

    static <T> T locked(Path journal, String receipt, Work<T> work) throws SQLException {
        Path dir = journal.resolve(receipt);
        // 같은 JVM은 먼저 직렬화한다. 프로세스 사이에서는 같은 디렉터리의 파일 잠금을 쓴다.
        synchronized (LOCKS[Math.floorMod(receipt.hashCode(), LOCKS.length)]) {
            try {
                Files.createDirectories(dir);
                try (var channel =
                        FileChannel.open(dir.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                    // 채널을 닫으면 이 채널에서 잡은 잠금도 풀린다.
                    channel.lock();
                    return work.run(new ExportJournal(dir, receipt));
                }
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    State readState() throws IOException {
        if (Files.notExists(state)) {
            if (!needsSnapshot()) {
                throw new IOException("missing export state");
            }
            writeState(State.PREPARING);
            return State.PREPARING;
        }
        try {
            String value = Files.readString(state);
            String prefix = receipt + "\n";
            if (!value.startsWith(prefix)) {
                throw new IOException("export receipt mismatch");
            }
            return State.valueOf(value.substring(prefix.length()));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("invalid export state");
        }
    }

    void writeState(State next) throws IOException {
        replace(state, (receipt + "\n" + next.name()).getBytes(StandardCharsets.UTF_8));
    }

    private boolean needsSnapshot() {
        return Files.notExists(snapshot) && Files.notExists(checksum);
    }

    @FunctionalInterface
    interface Report {
        byte[] create() throws SQLException;
    }

    byte[] snapshot(State current, Report report) throws IOException, SQLException {
        if (current == State.PREPARING && needsSnapshot()) {
            byte[] data = report.create();
            writeSnapshot(data);
            return data;
        }
        byte[] data = Files.readAllBytes(snapshot);
        if (!MessageDigest.isEqual(digest(receipt, data), Files.readAllBytes(checksum))) {
            throw new IOException("export snapshot mismatch");
        }
        return data;
    }

    void writeSnapshot(byte[] data) throws IOException {
        // 검증값에 접수번호를 포함해 다른 요청의 파일 두 개가 함께 옮겨져도 전송을 막는다.
        replace(checksum, digest(receipt, data));
        replace(snapshot, data);
    }

    private static byte[] digest(String receipt, byte[] data) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(receipt.getBytes(StandardCharsets.US_ASCII));
            return digest.digest(data);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException(unavailable);
        }
    }

    private static void replace(Path file, byte[] data) throws IOException {
        Path directory = file.getParent();
        if (directory == null) {
            throw new IOException("missing export directory");
        }
        Path temp = Files.createTempFile(directory, "pending-", ".tmp");
        try {
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                var buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}

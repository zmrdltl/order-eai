package eai.service.export;

import eai.model.Receipt;
import eai.repository.OrderRepository;
import eai.service.export.ExportJournal.State;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.function.Consumer;

public record ExportService(
        OrderRepository orders, Path journal, Upload upload, String environment, Consumer<String> audit) {
    public ExportService(OrderRepository orders, Path journal, Upload upload) {
        this(orders, journal, upload, "test", ignored -> {});
    }

    public record Job(String receipt, State state, boolean created) {}

    public String receipt(String key) {
        if (!Receipt.validKey(key)) {
            throw new IllegalArgumentException();
        }
        return Receipt.of("export-" + environment, orders.applicantKey(), key);
    }

    public Job request(String key) throws SQLException {
        String receipt = receipt(key);
        return ExportJournal.locked(journal, receipt, entry -> publish(entry, receipt));
    }

    private Job publish(ExportJournal entry, String receipt) throws IOException, SQLException {
        var progress = entry.readState();
        State current = progress.state();
        return switch (current) {
            case SENDING, SENT, UNCERTAIN -> new Job(receipt, current, false);
            case PREPARING, READY -> {
                byte[] data = entry.snapshot(progress, () -> ReportCsv.create(orders, receipt, audit));
                if (current == State.PREPARING) {
                    entry.writeState(State.READY);
                    audit.accept("export " + receipt + " SNAPSHOT_READY");
                }
                yield send(entry, receipt, data);
            }
        };
    }

    private Job send(ExportJournal entry, String receipt, byte[] data) throws IOException {
        entry.writeState(State.SENDING);
        audit.accept("export " + receipt + " SENDING");
        State next;
        try {
            next = switch (upload.send(receipt, data)) {
                case SENT -> State.SENT;
                case NOT_STARTED -> State.READY;
                case UNCERTAIN -> State.UNCERTAIN;
            };
        } catch (IOException | RuntimeException failure) {
            next = State.UNCERTAIN;
        }
        entry.writeState(next);
        return new Job(receipt, next, true);
    }
}

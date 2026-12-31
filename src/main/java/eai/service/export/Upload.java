package eai.service.export;

import eai.parser.AccessResponseParser;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Consumer;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPReply;

public interface Upload {
    enum Outcome {
        SENT,
        NOT_STARTED,
        UNCERTAIN
    }

    Outcome send(String receipt, byte[] csv) throws IOException;

    static Upload directory(Path path) throws IOException {
        Files.createDirectories(path);
        return (receipt, csv) -> {
            Files.write(path.resolve(receipt + ".csv"), csv, StandardOpenOption.CREATE_NEW);
            return Outcome.SENT;
        };
    }

    static Upload ftp(AccessResponseParser.Endpoint ftp, String name, Duration limit, Consumer<String> audit) {
        if (!name.matches("[가-힣]{1,40}") || !ftp.service().isEmpty()) {
            throw new IllegalArgumentException();
        }
        return (receipt, csv) -> {
            if (!receipt.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException();
            }
            String filename = name + "_" + receipt + "_" + UUID.randomUUID() + ".csv";
            var failure = FtpFailure.CONNECT_FAILED;
            try (var client = new TimedFtp(limit)) {
                client.connect(InetAddress.getByName(ftp.host()), ftp.port());
                if (!FTPReply.isPositiveCompletion(client.getReplyCode())) {
                    return failure.report(audit, receipt);
                }
                failure = FtpFailure.LOGIN_FAILED;
                if (!client.login(ftp.user(), ftp.password())) {
                    return failure.report(audit, receipt);
                }
                failure = FtpFailure.TYPE_FAILED;
                if (!client.setFileType(FTP.BINARY_FILE_TYPE)) {
                    return failure.report(audit, receipt);
                }
                failure = FtpFailure.DIRECTORY_FAILED;
                if (!ftp.directory().isEmpty() && !client.changeWorkingDirectory(ftp.directory())) {
                    return failure.report(audit, receipt);
                }
                client.enterLocalPassiveMode();
                failure = FtpFailure.LIST_FAILED;
                String[] existing = client.listNames();
                if (existing == null || !FTPReply.isPositiveCompletion(client.getReplyCode())) {
                    return failure.report(audit, receipt);
                }
                if (java.util.Arrays.stream(existing).anyMatch(path -> path.contains(receipt))) {
                    return FtpFailure.RECEIPT_FOUND.report(audit, receipt);
                }
                failure = FtpFailure.STORE_FAILED;
                // 서버가 임의로 이름을 바꾸지 않도록 매 전송에 새 파일명을 지정한다.
                try (var stream = client.storeFileStream(filename)) {
                    if (stream == null) {
                        int code = client.getReplyCode();
                        return FTPReply.isNegativeTransient(code) || FTPReply.isNegativePermanent(code)
                                ? FtpFailure.STORE_REJECTED.report(audit, receipt)
                                : failure.report(audit, receipt);
                    }
                    failure = FtpFailure.WRITE_FAILED;
                    stream.write(csv);
                }
                failure = FtpFailure.ACK_FAILED;
                if (!client.completePendingCommand()) {
                    return failure.report(audit, receipt);
                }
                failure = FtpFailure.VERIFY_FAILED;
                String[] files = client.listNames();
                if (files == null || !FTPReply.isPositiveCompletion(client.getReplyCode())) {
                    return failure.report(audit, receipt);
                }
                long matches = java.util.Arrays.stream(files)
                        .map(path -> path.substring(path.lastIndexOf('/') + 1))
                        .filter(filename::equals)
                        .count();
                return matches == 1 ? Outcome.SENT : failure.report(audit, receipt);
            } catch (IOException ignored) {
                return failure.report(audit, receipt);
            }
        };
    }
}

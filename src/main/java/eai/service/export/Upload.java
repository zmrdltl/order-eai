package eai.service.export;

import eai.parser.AccessResponseParser;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.UUID;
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

    static Upload ftp(AccessResponseParser.Endpoint ftp, String name, Duration limit) {
        if (!name.matches("[가-힣]{1,40}") || !ftp.service().isEmpty()) {
            throw new IllegalArgumentException();
        }
        return (receipt, csv) -> {
            if (!receipt.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException();
            }
            String filename = name + "_" + receipt + "_" + UUID.randomUUID() + ".csv";
            boolean started = false;
            try (var client = new TimedFtp(limit)) {
                client.setControlEncoding("UTF-8");
                client.setConnectTimeout(3000);
                client.setDefaultTimeout(5000);
                client.setDataTimeout(Duration.ofSeconds(5));
                client.setIpAddressFromPasvResponse(false);
                client.connect(InetAddress.getByName(ftp.host()), ftp.port());
                if (!FTPReply.isPositiveCompletion(client.getReplyCode())
                        || !client.login(ftp.user(), ftp.password())
                        || !client.setFileType(FTP.BINARY_FILE_TYPE)) {
                    return Outcome.NOT_STARTED;
                }
                if (!ftp.directory().isEmpty() && !client.changeWorkingDirectory(ftp.directory())) {
                    return Outcome.NOT_STARTED;
                }
                client.enterLocalPassiveMode();
                String[] existing = client.listNames();
                if (existing == null || !FTPReply.isPositiveCompletion(client.getReplyCode())) {
                    return Outcome.NOT_STARTED;
                }
                if (java.util.Arrays.stream(existing).anyMatch(path -> path.contains(receipt))) {
                    return Outcome.UNCERTAIN;
                }
                started = true;
                // 서버가 임의로 이름을 바꾸지 않도록 매 전송에 새 파일명을 지정한다.
                try (var stream = client.storeFileStream(filename)) {
                    if (stream == null) {
                        int code = client.getReplyCode();
                        return FTPReply.isNegativeTransient(code) || FTPReply.isNegativePermanent(code)
                                ? Outcome.NOT_STARTED
                                : Outcome.UNCERTAIN;
                    }
                    stream.write(csv);
                }
                if (!client.completePendingCommand()) {
                    return Outcome.UNCERTAIN;
                }
                String[] files = client.listNames();
                if (files == null || !FTPReply.isPositiveCompletion(client.getReplyCode())) {
                    return Outcome.UNCERTAIN;
                }
                long matches = java.util.Arrays.stream(files)
                        .map(path -> path.substring(path.lastIndexOf('/') + 1))
                        .filter(filename::equals)
                        .count();
                return matches == 1 ? Outcome.SENT : Outcome.UNCERTAIN;
            } catch (IOException failure) {
                return started ? Outcome.UNCERTAIN : Outcome.NOT_STARTED;
            }
        };
    }
}

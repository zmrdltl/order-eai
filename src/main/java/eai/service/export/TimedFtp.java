package eai.service.export;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Timer;
import java.util.TimerTask;
import org.apache.commons.net.ftp.FTPClient;

// 소켓의 읽기 제한 시간만으로는 서버가 데이터를 받지 않을 때 쓰기를 중단할 수 없다.
final class TimedFtp extends FTPClient implements AutoCloseable {
    private final Duration limit;
    private final Timer timer = new Timer("ftp-deadline", true);
    private volatile Socket data;
    private volatile boolean expired;

    TimedFtp(Duration limit) {
        this.limit = limit;
        setControlEncoding("UTF-8");
        setConnectTimeout(3000);
        setDefaultTimeout(5000);
        setDataTimeout(Duration.ofSeconds(5));
        setIpAddressFromPasvResponse(false);
    }

    @Override
    protected void _connectAction_() throws IOException {
        Socket control = _socket_;
        timer.schedule(
                new TimerTask() {
                    @Override
                    public void run() {
                        expired = true;
                        closeSocket(data);
                        closeSocket(control);
                    }
                },
                limit.toMillis());
        super._connectAction_();
    }

    @Override
    protected Socket _openDataConnection_(String command, String path) throws IOException {
        Socket socket = super._openDataConnection_(command, path);
        data = socket;
        // 타이머가 이전 소켓을 닫는 사이에 새 연결이 열릴 수도 있다.
        if (expired) {
            closeSocket(socket);
            throw new SocketTimeoutException();
        }
        return socket;
    }

    private static void closeSocket(Socket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        timer.cancel();
        closeSocket(data);
        try {
            disconnect();
        } catch (IOException ignored) {
        }
    }
}

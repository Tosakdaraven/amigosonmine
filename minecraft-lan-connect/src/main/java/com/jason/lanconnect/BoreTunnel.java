package com.jason.lanconnect;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cliente do túnel TCP público bore.pub (protocolo do projeto ekzhang/bore):
 * conexão de controle na porta 7835, mensagens JSON delimitadas por byte nulo.
 * O host pede uma porta pública ({"Hello":0}), o relay responde com a porta
 * ({"Hello":12345}) e avisa cada visita ({"Connection":"<uuid>"}); para cada
 * visita o host abre uma nova conexão, manda {"Accept":"<uuid>"} e repassa os
 * bytes para a porta local do jogo. Assim quem está em outra cidade entra sem
 * VPN e sem abrir porta no roteador.
 */
public class BoreTunnel {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final String RELAY_HOST = "bore.pub";
    private static final int RELAY_CONTROL_PORT = 7835;
    private static final Pattern HELLO = Pattern.compile("\"Hello\"\\s*:\\s*(\\d+)");
    private static final Pattern CONNECTION = Pattern.compile("\"Connection\"\\s*:\\s*\"([^\"]+)\"");

    private final int localPort;
    private final Consumer<Integer> onCodeReady;
    private final Consumer<String> onError;
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    private volatile boolean running;
    private volatile int publicPort;
    private Thread thread;

    public BoreTunnel(int localPort, Consumer<Integer> onCodeReady, Consumer<String> onError) {
        this.localPort = localPort;
        this.onCodeReady = onCodeReady;
        this.onError = onError;
    }

    public int getLocalPort() {
        return localPort;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::controlLoop, "lanconnect-tunnel");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        for (Socket socket : openSockets) {
            try { socket.close(); } catch (IOException ignored) {}
        }
        openSockets.clear();
        if (thread != null) thread.interrupt();
    }

    private void controlLoop() {
        int requestedPort = 0;
        boolean announced = false;
        long backoffMs = 2000;
        while (running) {
            try (Socket control = new Socket()) {
                openSockets.add(control);
                control.connect(new InetSocketAddress(RELAY_HOST, RELAY_CONTROL_PORT), 10000);
                control.setTcpNoDelay(true);
                control.setKeepAlive(true);
                // O relay manda Heartbeat periodicamente; se nada chegar por
                // 90s a conexão morreu de verdade e só então reconectamos.
                control.setSoTimeout(90000);
                send(control, "{\"Hello\":" + requestedPort + "}");
                String reply = readMessage(control.getInputStream());
                Matcher hello = HELLO.matcher(reply);
                if (!hello.find()) {
                    // Porta pedida ainda ocupada (sessão anterior não liberou)
                    // ou erro do relay: espera com calma antes de tentar de
                    // novo, senão vira um loop caindo a cada segundo.
                    throw new IOException("Relay recusou a porta: " + reply);
                }
                backoffMs = 2000;
                int port = Integer.parseInt(hello.group(1));
                if (port != publicPort || !announced) {
                    publicPort = port;
                    requestedPort = port;
                    announced = true;
                    onCodeReady.accept(port);
                }
                LOGGER.info("LAN Connect tunnel ready: {}:{} -> localhost:{}", RELAY_HOST, port, localPort);
                InputStream in = control.getInputStream();
                while (running) {
                    String message = readMessage(in);
                    if (message.contains("Heartbeat")) {
                        // Sinal de vida do relay: só consumir e seguir.
                        continue;
                    }
                    if (message.contains("\"Error\"")) {
                        throw new IOException("Erro do relay: " + message);
                    }
                    Matcher connection = CONNECTION.matcher(message);
                    if (connection.find()) {
                        String id = connection.group(1);
                        Thread proxy = new Thread(() -> accept(id), "lanconnect-tunnel-proxy");
                        proxy.setDaemon(true);
                        proxy.start();
                    }
                }
            } catch (Exception e) {
                if (!running) return;
                LOGGER.warn("LAN Connect tunnel caiu, tentando de novo em {}ms", backoffMs, e);
                onError.accept("O túnel caiu, tentando reconectar...");
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException interrupted) {
                    return;
                }
                // Espera crescente (2s, 4s, 8s... até 30s): reconectar sem
                // parar derruba a sessão nova e lota o chat de avisos.
                backoffMs = Math.min(backoffMs * 2, 30000);
            } finally {
                openSockets.removeIf(Socket::isClosed);
            }
        }
    }

    /** Aceita uma visita do relay e repassa os bytes para o jogo local. */
    private void accept(String id) {
        Socket relay = null;
        Socket local = null;
        try {
            relay = new Socket();
            openSockets.add(relay);
            relay.connect(new InetSocketAddress(RELAY_HOST, RELAY_CONTROL_PORT), 10000);
            relay.setTcpNoDelay(true);
            relay.setKeepAlive(true);
            send(relay, "{\"Accept\":\"" + id + "\"}");
            local = new Socket();
            openSockets.add(local);
            local.connect(new InetSocketAddress("127.0.0.1", localPort), 10000);
            local.setTcpNoDelay(true);
            Socket relaySocket = relay;
            Socket localSocket = local;
            Thread up = new Thread(() -> pump(localSocket, relaySocket), "lanconnect-tunnel-up");
            up.setDaemon(true);
            up.start();
            pump(relaySocket, localSocket);
        } catch (Exception e) {
            LOGGER.warn("LAN Connect tunnel: falha ao aceitar visita", e);
        } finally {
            closeQuietly(relay);
            closeQuietly(local);
        }
    }

    private void pump(Socket from, Socket to) {
        byte[] buffer = new byte[16384];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try { to.shutdownOutput(); } catch (IOException ignored) {}
        }
    }

    private void send(Socket socket, String json) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(json.getBytes(StandardCharsets.UTF_8));
        out.write(0);
        out.flush();
    }

    /** Lê uma mensagem JSON delimitada por byte nulo (limite do bore: 256 bytes). */
    private String readMessage(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == 0) {
                return buffer.toString(StandardCharsets.UTF_8);
            }
            buffer.write(b);
            if (buffer.size() > 1024) throw new IOException("Mensagem do túnel grande demais");
        }
        throw new IOException("Túnel fechou a conexão");
    }

    private void closeQuietly(Socket socket) {
        if (socket == null) return;
        openSockets.remove(socket);
        try { socket.close(); } catch (IOException ignored) {}
    }
}

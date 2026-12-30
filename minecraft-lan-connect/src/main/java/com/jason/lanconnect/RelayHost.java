package com.jason.lanconnect;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.incubator.codec.quic.QuicChannel;
import io.netty.incubator.codec.quic.QuicClientCodecBuilder;
import io.netty.incubator.codec.quic.QuicSslContext;
import io.netty.incubator.codec.quic.QuicSslContextBuilder;
import io.netty.incubator.codec.quic.QuicStreamChannel;
import io.netty.incubator.codec.quic.QuicStreamType;
import org.slf4j.Logger;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.TimeUnit;

/**
 * Estilo Essential/e4mc: quem hospeda abre o mundo para LAN e o mod conecta
 * PARA FORA, sozinho, num servidor relay público gratuito (rede e4mc.link,
 * projeto aberto MIT). O relay entrega um endereço público
 * (ex.: amber-fox.eu.e4mc.link) e quem entra conecta nesse endereço como se
 * fosse um servidor comum; o relay repassa o tráfego de volta para este PC.
 * Nada de roteador, UPnP, firewall ou VPN: a conexão é de saída, igual ao
 * Essential. O transporte é QUIC (o mesmo do e4mc), com keepalive, então a
 * sessão fica estável; se cair, reconecta sozinho em silêncio e só avisa no
 * chat se o endereço mudar.
 */
public class RelayHost {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String BROKER_URL = "https://broker.e4mc.link/getBestRelay";
    private static final String[] FALLBACK_RELAYS = {
            "eu.e4mc.link", "na.e4mc.link", "de.e4mc.link", "jp.e4mc.link"
    };
    private static final int RELAY_PORT = 25575;

    public interface Listener {
        void onReady(String domain);
        void onProblem(String message);
        void onBroadcast(String message);
    }

    private final int localPort;
    private final Listener listener;
    private volatile boolean running = false;
    private volatile String currentDomain = null;
    private Thread thread;
    private EventLoopGroup group;
    private volatile Channel datagramChannel;
    private volatile QuicChannel quicChannel;

    public RelayHost(int localPort, Listener listener) {
        this.localPort = localPort;
        this.listener = listener;
    }

    public int getLocalPort() {
        return localPort;
    }

    public void start() {
        running = true;
        thread = new Thread(this::runLoop, "lanconnect-relay");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        closeChannels();
        if (group != null) {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        }
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void closeChannels() {
        try {
            if (quicChannel != null) quicChannel.close();
        } catch (Exception ignored) {
        }
        try {
            if (datagramChannel != null) datagramChannel.close();
        } catch (Exception ignored) {
        }
    }

    /** Mantém a sessão viva enquanto o mundo estiver aberto. Se o relay
     *  oscilar, reconecta sozinho com espera crescente, sem lotar o chat:
     *  só avisa de novo se o endereço público mudar. */
    private void runLoop() {
        group = new NioEventLoopGroup(2);
        long[] backoffSeconds = {2, 5, 10, 20, 30};
        int failures = 0;
        boolean warned = false;
        while (running) {
            try {
                connectOnce();
                failures = 0;
            } catch (Exception e) {
                if (!running) break;
                LOGGER.warn("LAN Connect relay session ended: {}", e.toString());
                failures++;
                if (currentDomain == null && failures >= 3 && !warned) {
                    warned = true;
                    listener.onProblem("Não consegui conectar no servidor de entrada "
                            + "ainda; continuo tentando sozinho. Confira se a internet "
                            + "está normal e aguarde um pouquinho.");
                }
            }
            if (!running) break;
            long wait = backoffSeconds[Math.min(failures, backoffSeconds.length - 1)];
            try {
                Thread.sleep(wait * 1000L);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private String[] pickRelay() {
        // O broker escolhe o relay mais perto de quem hospeda (menor latência).
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(8)).build();
            HttpRequest request = HttpRequest.newBuilder(new URI(BROKER_URL))
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(8))
                    .build();
            HttpResponse<String> response =
                    client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
                String host = json.get("host").getAsString();
                int port = json.has("port") ? json.get("port").getAsInt() : RELAY_PORT;
                LOGGER.info("LAN Connect relay: {}:{}", host, port);
                return new String[]{host, String.valueOf(port)};
            }
        } catch (Exception e) {
            LOGGER.warn("LAN Connect broker failed, using fallback relay: {}", e.toString());
        }
        return new String[]{FALLBACK_RELAYS[0], String.valueOf(RELAY_PORT)};
    }

    private void connectOnce() throws Exception {
        String[] relay = pickRelay();
        String relayHost = relay[0];
        int relayPort = Integer.parseInt(relay[1]);

        QuicSslContext sslContext = QuicSslContextBuilder.forClient()
                .applicationProtocols("quiclime")
                .build();
        ChannelHandler codec = new QuicClientCodecBuilder()
                .sslContext(sslContext)
                .sslEngineProvider(channel -> sslContext.newEngine(channel.alloc(), relayHost, relayPort))
                .initialMaxStreamsBidirectional(512)
                .maxIdleTimeout(30, TimeUnit.SECONDS)
                .initialMaxData(4611686018427387903L)
                .initialMaxStreamDataBidirectionalRemote(1250000)
                .initialMaxStreamDataBidirectionalLocal(1250000)
                .initialMaxStreamDataUnidirectional(1250000)
                .build();

        datagramChannel = new Bootstrap()
                .group(group)
                .channel(NioDatagramChannel.class)
                .handler(codec)
                .bind(0)
                .sync()
                .channel();

        quicChannel = QuicChannel.newBootstrap(datagramChannel)
                .streamHandler(new ChannelInitializer<QuicStreamChannel>() {
                    @Override
                    protected void initChannel(QuicStreamChannel ch) {
                        // Cada stream nova é um jogador entrando pelo relay:
                        // repassa os bytes direto para o mundo LAN local.
                        ch.pipeline().addLast(new ProxyHandler());
                    }
                })
                .handler(new ChannelInboundHandlerAdapter() {
                    @Override
                    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                        LOGGER.warn("LAN Connect QUIC error: {}", cause.toString());
                    }
                })
                .remoteAddress(new InetSocketAddress(relayHost, relayPort))
                .connect()
                .get(20, TimeUnit.SECONDS);

        QuicStreamChannel control = quicChannel
                .createStream(QuicStreamType.BIDIRECTIONAL,
                        new ChannelInitializer<QuicStreamChannel>() {
                            @Override
                            protected void initChannel(QuicStreamChannel ch) {
                                ch.pipeline().addLast(new ControlHandler());
                            }
                        })
                .get(20, TimeUnit.SECONDS);

        writeControl(control, "{\"kind\":\"probe_capabilities\"}");
        writeControl(control, "{\"kind\":\"request_domain_assignment\"}");

        // Fica aqui até a sessão cair ou o mundo fechar; o runLoop reconecta.
        quicChannel.closeFuture().sync();
        closeChannels();
        if (running) {
            throw new IllegalStateException("relay session closed");
        }
    }

    private void writeControl(QuicStreamChannel control, String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ByteBuf buf = Unpooled.buffer(bytes.length + 5);
        int value = bytes.length;
        while ((value & 0xFFFFFF80) != 0) {
            buf.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        buf.writeByte(value);
        buf.writeBytes(bytes);
        control.writeAndFlush(buf);
    }

    /** Canal de controle do relay: mensagens varint + JSON. Tipos
     *  desconhecidos são ignorados, nunca derrubam a sessão. */
    private class ControlHandler extends ChannelInboundHandlerAdapter {
        private final ByteBuf cumulation = Unpooled.buffer();

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ByteBuf in = (ByteBuf) msg;
            try {
                cumulation.writeBytes(in);
            } finally {
                in.release();
            }
            while (true) {
                cumulation.markReaderIndex();
                int length = readVarInt(cumulation);
                if (length < 0 || cumulation.readableBytes() < length) {
                    cumulation.resetReaderIndex();
                    return;
                }
                byte[] bytes = new byte[length];
                cumulation.readBytes(bytes);
                cumulation.discardReadBytes();
                handle(new String(bytes, StandardCharsets.UTF_8));
            }
        }

        private int readVarInt(ByteBuf buf) {
            int result = 0;
            int shift = 0;
            while (true) {
                if (!buf.isReadable()) return -1;
                byte b = buf.readByte();
                result |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
                shift += 7;
                if (shift > 28) return -1;
            }
        }

        private void handle(String json) {
            try {
                JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                String kind = obj.has("kind") ? obj.get("kind").getAsString() : "";
                switch (kind) {
                    case "domain_assignment_complete" -> {
                        String domain = obj.get("domain").getAsString();
                        if (!domain.equals(currentDomain)) {
                            currentDomain = domain;
                            listener.onReady(domain);
                        }
                    }
                    case "request_message_broadcast" -> {
                        if (obj.has("message")) {
                            listener.onBroadcast(obj.get("message").getAsString());
                        }
                    }
                    default -> LOGGER.debug("LAN Connect relay message: {}", kind);
                }
            } catch (Exception e) {
                LOGGER.warn("LAN Connect control message ignored: {}", e.toString());
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOGGER.warn("LAN Connect control channel error: {}", cause.toString());
        }
    }

    /** Repassa uma conexão de jogador (stream QUIC) para o mundo LAN local. */
    private class ProxyHandler extends ChannelInboundHandlerAdapter {
        private Channel tcp;
        private boolean tcpReady = false;
        private final Queue<ByteBuf> pending = new ArrayDeque<>();

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            Channel stream = ctx.channel();
            new Bootstrap()
                    .group(group)
                    .channel(NioSocketChannel.class)
                    .handler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelRead(ChannelHandlerContext tcpCtx, Object msg) {
                            stream.writeAndFlush(msg);
                        }

                        @Override
                        public void channelInactive(ChannelHandlerContext tcpCtx) {
                            stream.close();
                        }

                        @Override
                        public void exceptionCaught(ChannelHandlerContext tcpCtx, Throwable cause) {
                            tcpCtx.close();
                            stream.close();
                        }
                    })
                    .connect("127.0.0.1", localPort)
                    .addListener(future -> {
                        if (future.isSuccess()) {
                            tcp = ((io.netty.channel.ChannelFuture) future).channel();
                            tcpReady = true;
                            ByteBuf queued;
                            while ((queued = pending.poll()) != null) {
                                tcp.write(queued);
                            }
                            tcp.flush();
                        } else {
                            ByteBuf queued;
                            while ((queued = pending.poll()) != null) {
                                queued.release();
                            }
                            stream.close();
                        }
                    });
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (tcpReady && tcp != null && tcp.isActive()) {
                tcp.writeAndFlush(msg);
            } else {
                pending.add((ByteBuf) msg);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            if (tcp != null) tcp.close();
            ByteBuf queued;
            while ((queued = pending.poll()) != null) {
                queued.release();
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
            if (tcp != null) tcp.close();
        }
    }
}

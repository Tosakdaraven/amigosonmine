package com.jason.lanconnect;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.nio.charset.StandardCharsets;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Mod(LanConnectMod.MOD_ID)
public class LanConnectMod {
    public static final String MOD_ID = "lanconnect";
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Pattern LAN_PATTERN = Pattern.compile("\\[MOTD](.*?)\\[/MOTD]\\[AD](\\d+)\\[/AD]");
    private RelayHost relayHost;

    public LanConnectMod() {
        if (FMLEnvironment.dist == Dist.CLIENT) {
            MinecraftForge.EVENT_BUS.register(this);
        }
    }

    /** Host side: keep the integrated server in offline mode at all times,
     *  including BEFORE opening to LAN (publishing resets authentication),
     *  so original and offline ("pirata") accounts can both join. */
    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server != null && server.usesAuthentication()) {
            server.setUsesAuthentication(false);
            LOGGER.info("LAN world set to offline mode (original + pirata can join)");
        }
        // Mundo aberto para LAN: estilo Essential. O mod conecta sozinho
        // num servidor relay publico e mostra o endereco para quem esta
        // longe entrar, sem roteador, sem firewall e sem VPN. Fecha junto
        // com o mundo.
        if (server != null && server.isPublished() && server.getPort() > 0) {
            if (relayHost == null || relayHost.getLocalPort() != server.getPort()) {
                if (relayHost != null) relayHost.stop();
                chat(Component.literal("Preparando a entrada dos seus amigos..."));
                relayHost = new RelayHost(server.getPort(), new RelayHost.Listener() {
                    @Override
                    public void onReady(String domain) {
                        announceAddress(domain);
                    }

                    @Override
                    public void onProblem(String message) {
                        chat(Component.literal(message).withStyle(ChatFormatting.YELLOW));
                    }

                    @Override
                    public void onBroadcast(String message) {
                        chat(Component.literal(message));
                    }
                });
                relayHost.start();
            }
        } else if (relayHost != null) {
            relayHost.stop();
            relayHost = null;
        }
    }

    /** Relay chat as unsigned system messages. Signed chat from an original
     *  account fails validation on an offline ("pirata") client and kicks it
     *  with "Falha ao validar a mensagem de chat". */
    @SubscribeEvent
    public void onServerChat(ServerChatEvent event) {
        event.setCanceled(true);
        String name = event.getPlayer().getGameProfile().getName();
        String message = event.getMessage().getString();
        event.getPlayer().getServer().getPlayerList().broadcastSystemMessage(
                Component.literal("<" + name + "> " + message), false);
    }

    private void announceAddress(String domain) {
        // Formato facil de sempre, Nome:endereco, clicavel para copiar.
        // Quem entra digita isso no campo da tela inicial (ou cola o
        // endereco direto em Conexao Direta, ate sem o mod) e cai no mundo.
        Minecraft mc = Minecraft.getInstance();
        String hostName = mc.player != null ? mc.player.getGameProfile().getName() : "Jogador";
        String address = hostName + ":" + domain;
        Component message = Component.literal("Pronto! Passe este endereco para quem vai entrar (clique para copiar): ")
                .append(Component.literal(address).withStyle(Style.EMPTY
                        .withColor(ChatFormatting.GREEN).withBold(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, address))));
        chat(message);
    }

    private void chat(Component message) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) mc.player.displayClientMessage(message, false);
        });
    }

    @SubscribeEvent
    public void onScreenInit(ScreenEvent.Init.Post event) {
        if (!(event.getScreen() instanceof TitleScreen title)) return;

        int boxWidth = 170;
        int x = title.width - boxWidth - 12;
        int y = title.height / 2 - 40;

        EditBox input = new EditBox(Minecraft.getInstance().font, x, y, boxWidth, 20,
                Component.literal("Nome:Porta"));
        input.setHint(Component.literal("Maria:amber-fox.eu.e4mc.link"));
        input.setMaxLength(80);

        Button connect = Button.builder(Component.literal("Conectar"), button -> {
            String text = input.getValue().trim();
            if (text.isEmpty()) return;
            button.active = false;
            button.setMessage(Component.literal("Procurando..."));
            new Thread(() -> findAndConnect(title, text, button), "lanconnect-search").start();
        }).bounds(x, y + 24, boxWidth, 20).build();

        event.addListener(input);
        event.addListener(connect);
    }

    private void findAndConnect(TitleScreen title, String text, Button button) {
        // Endereco do relay: Nome:amber-fox.eu.e4mc.link (ou so o dominio).
        // Conecta no dominio como um servidor comum; o relay repassa para
        // o PC de quem hospeda, de qualquer cidade, sem configurar nada.
        Matcher relay = Pattern.compile("([a-zA-Z0-9-]+\\.[a-zA-Z0-9-]+\\.e4mc\\.link)").matcher(text);
        if (relay.find()) {
            connectDomain(title, relay.group(1).toLowerCase(), text);
            return;
        }
        // Nome@IP:porta tambem vale, para quem preferir ver o IP.
        Matcher namedIp = Pattern.compile("^.+@([0-9a-zA-Z.\\-]+):(\\d{1,5})$").matcher(text);
        if (namedIp.matches()) {
            int port = Integer.parseInt(namedIp.group(2));
            if (port < 1 || port > 65535) {
                fail(button, "Porta invalida");
                return;
            }
            connect(title, namedIp.group(1), port, text);
            return;
        }
        String[] parts = text.split(":", 2);
        if (parts.length != 2) {
            fail(button, "Use o endereco que ela passou");
            return;
        }
        String name = parts[0].trim();
        int port;
        try {
            port = Integer.parseInt(parts[1].trim());
            if (port < 1 || port > 65535) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            fail(button, "Porta invalida");
            return;
        }

        // If the player typed an IP/host instead of a name, connect directly.
        if (name.contains(".") || name.equalsIgnoreCase("localhost")) {
            connect(title, name, port, text);
            return;
        }

        // Nome:porta puro procura na mesma rede (mesma casa), como antes.
        String foundIp = searchLan(name, port);
        if (foundIp == null) foundIp = scanSubnet(port);
        if (foundIp != null) {
            connect(title, foundIp, port, text);
            return;
        }
        fail(button, "Nao achei; peca o endereco completo");
    }

    /** Listens to Minecraft's LAN multicast announcements (224.0.2.60:4445). */
    private String searchLan(String name, int port) {
        String portOnlyMatch = null;
        long deadline = System.currentTimeMillis() + 3500;
        try (MulticastSocket socket = new MulticastSocket(4445)) {
            socket.setSoTimeout(1000);
            InetAddress group = InetAddress.getByName("224.0.2.60");
            socket.joinGroup(group);
            byte[] buffer = new byte[1024];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                }
                String message = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                Matcher matcher = LAN_PATTERN.matcher(message);
                if (!matcher.find()) continue;
                String motd = matcher.group(1);
                int announcedPort = Integer.parseInt(matcher.group(2));
                // LAN MOTD format is "<player> - <world name>".
                String owner = motd.split(" - ", 2)[0].trim();
                if (announcedPort == port && (owner.equalsIgnoreCase(name)
                        || motd.toLowerCase().contains(name.toLowerCase()))) {
                    return packet.getAddress().getHostAddress();
                }
                // Port matches but the name in the announcement differs
                // (offline launchers often announce another name): remember it
                // and use it if nothing better shows up.
                if (announcedPort == port) {
                    portOnlyMatch = packet.getAddress().getHostAddress();
                }
            }
            socket.leaveGroup(group);
        } catch (Exception e) {
            LOGGER.warn("LAN search failed", e);
        }
        return portOnlyMatch;
    }

    /** Fallback that does not depend on LAN announcements (firewalls often
     *  block them): try the port on every address of the local network. */
    private String scanSubnet(int port) {
        List<String> candidates = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (!(address instanceof Inet4Address)) continue;
                    String ip = address.getHostAddress();
                    String prefix = ip.substring(0, ip.lastIndexOf('.') + 1);
                    for (int i = 1; i < 255; i++) {
                        String candidate = prefix + i;
                        if (!candidate.equals(ip)) candidates.add(candidate);
                    }
                    candidates.add("127.0.0.1");
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Subnet scan setup failed", e);
            return null;
        }
        ExecutorService pool = Executors.newFixedThreadPool(64);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (String candidate : candidates) {
                futures.add(pool.submit(() -> {
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress(candidate, port), 350);
                        return candidate;
                    } catch (Exception e) {
                        return null;
                    }
                }));
            }
            for (Future<String> future : futures) {
                String result = future.get(10, TimeUnit.SECONDS);
                if (result != null) return result;
            }
        } catch (Exception e) {
            LOGGER.warn("Subnet scan failed", e);
        } finally {
            pool.shutdownNow();
        }
        return null;
    }

    private void connectDomain(TitleScreen title, String domain, String label) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            ServerAddress address = ServerAddress.parseString(domain);
            ServerData data = new ServerData(label, domain, false);
            ConnectScreen.startConnecting(title, mc, address, data, false);
        });
    }

    private void connect(TitleScreen title, String ip, int port, String label) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            ServerAddress address = ServerAddress.parseString(ip + ":" + port);
            ServerData data = new ServerData(label, ip + ":" + port, false);
            ConnectScreen.startConnecting(title, mc, address, data, false);
        });
    }

    private void fail(Button button, String message) {
        Minecraft.getInstance().execute(() -> {
            button.setMessage(Component.literal(message));
            button.active = true;
        });
    }
}

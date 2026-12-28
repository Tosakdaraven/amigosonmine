package com.jason.lanconnect;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Mod(LanConnectMod.MOD_ID)
public class LanConnectMod {
    public static final String MOD_ID = "lanconnect";
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Pattern LAN_PATTERN = Pattern.compile("\\[MOTD](.*?)\\[/MOTD]\\[AD](\\d+)\\[/AD]");

    public LanConnectMod() {
        if (FMLEnvironment.dist == Dist.CLIENT) {
            MinecraftForge.EVENT_BUS.register(this);
        }
    }

    @SubscribeEvent
    public void onScreenInit(ScreenEvent.Init.Post event) {
        if (!(event.getScreen() instanceof TitleScreen title)) return;

        int boxWidth = 170;
        int x = title.width - boxWidth - 12;
        int y = title.height / 2 - 40;

        EditBox input = new EditBox(Minecraft.getInstance().font, x, y, boxWidth, 20,
                Component.literal("Nome:Porta"));
        input.setHint(Component.literal("Ex: Jason:20908"));
        input.setMaxLength(64);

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
        String[] parts = text.split(":", 2);
        if (parts.length != 2) {
            fail(button, "Use Nome:Porta");
            return;
        }
        String name = parts[0].trim();
        int port;
        try {
            port = Integer.parseInt(parts[1].trim());
            if (port < 1 || port > 65535) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            fail(button, "Porta inválida");
            return;
        }

        // If the player typed an IP/host instead of a name, connect directly.
        if (name.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") || name.equalsIgnoreCase("localhost")) {
            connect(title, name, port, text);
            return;
        }

        String foundIp = searchLan(name, port);
        if (foundIp == null) {
            fail(button, "Não encontrado");
            return;
        }
        connect(title, foundIp, port, text);
    }

    /** Listens to Minecraft's LAN multicast announcements (224.0.2.60:4445). */
    private String searchLan(String name, int port) {
        long deadline = System.currentTimeMillis() + 8000;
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
                if (announcedPort == port && owner.equalsIgnoreCase(name)) {
                    return packet.getAddress().getHostAddress();
                }
                // Same port but a different name: still useful if only one world matches the port.
                if (announcedPort == port) {
                    LOGGER.info("LAN world on port {} belongs to {}, not {}", port, owner, name);
                }
            }
            socket.leaveGroup(group);
        } catch (Exception e) {
            LOGGER.warn("LAN search failed", e);
        }
        return null;
    }

    private void connect(TitleScreen title, String ip, int port, String label) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            ServerAddress address = ServerAddress.parseString(ip + ":" + port);
            ServerData data = new ServerData(label, ip + ":" + port, false);
            mc.setScreen(new ConnectScreen(title, mc, address, data, false));
        });
    }

    private void fail(Button button, String message) {
        Minecraft.getInstance().execute(() -> {
            button.setMessage(Component.literal(message));
            button.active = true;
        });
    }
}

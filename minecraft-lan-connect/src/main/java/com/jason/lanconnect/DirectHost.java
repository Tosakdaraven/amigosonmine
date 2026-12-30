package com.jason.lanconnect;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Modo direto (sem túnel, sem relay): abre a porta do mundo LAN no roteador
 * via UPnP (com NAT-PMP de reserva), descobre o IP público e entrega o
 * endereço para o outro jogador conectar direto neste PC, TCP de ponta a
 * ponta, igual um Radmin mas sem programa nenhum no meio.
 */
public class DirectHost {
    public interface Listener {
        /** Porta aberta (ou endereço montado) e IP público conhecidos. */
        void onReady(String publicIp, int externalPort, String method);
        /** Aviso em português simples para mostrar no chat de quem hospeda. */
        void onProblem(String message);
    }

    private final int localPort;
    private final Listener listener;
    private volatile boolean running;
    private Thread thread;

    // Dados para desfazer o mapeamento ao fechar o mundo.
    private String controlUrl;
    private String serviceType;
    private int mappedExternalPort = -1;
    private InetAddress natPmpGateway;

    public DirectHost(int localPort, Listener listener) {
        this.localPort = localPort;
        this.listener = listener;
    }

    public int getLocalPort() {
        return localPort;
    }

    public void start() {
        running = true;
        thread = new Thread(this::run, "lanconnect-direct");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        Thread t = thread;
        if (t != null) t.interrupt();
        // Fecha a porta no roteador em segundo plano, sem travar o jogo.
        new Thread(this::deleteMapping, "lanconnect-direct-close").start();
    }

    private void run() {
        try {
            String localIp = findLocalIp();
            if (localIp == null) {
                listener.onProblem("Não consegui descobrir o IP deste PC na rede de casa. "
                        + "Confira se ele está conectado no roteador e abra o mundo para LAN de novo.");
                return;
            }

            String routerExternalIp = null;
            boolean mapped = false;
            String method = null;

            // 1) UPnP: pede para o roteador abrir a porta sozinho.
            try {
                UpnpService service = discoverUpnp();
                if (service != null && running) {
                    controlUrl = service.controlUrl;
                    serviceType = service.serviceType;
                    routerExternalIp = soapGetExternalIp(service);
                    int external = tryAddPortMapping(service, localIp);
                    if (external > 0) {
                        mapped = true;
                        mappedExternalPort = external;
                        method = "UPnP";
                    }
                }
            } catch (Exception ignored) {
                // Cai para o NAT-PMP abaixo.
            }

            // 2) NAT-PMP de reserva (alguns roteadores só têm esse).
            if (!mapped && running) {
                try {
                    NatPmpResult result = tryNatPmp(localIp);
                    if (result != null) {
                        mapped = true;
                        mappedExternalPort = result.externalPort;
                        natPmpGateway = result.gateway;
                        if (routerExternalIp == null) routerExternalIp = result.externalIp;
                        method = "NAT-PMP";
                    }
                } catch (Exception ignored) {
                }
            }

            if (!running) return;

            // 3) IP público de verdade, visto de fora da casa.
            String publicIp = fetchPublicIp();
            if (publicIp == null) publicIp = routerExternalIp;

            if (publicIp == null) {
                listener.onProblem("Não consegui descobrir seu IP público. "
                        + "Confira sua internet e abra o mundo para LAN de novo.");
                return;
            }

            // 4) Diagnóstico de CGNAT / NAT duplo: nesses casos a conexão
            // direta não chega neste PC, e a pessoa precisa saber o porquê.
            boolean cgnat = isCgnatOrPrivate(routerExternalIp)
                    || (routerExternalIp != null && !routerExternalIp.equals(publicIp));
            if (cgnat) {
                listener.onProblem("Sua internet parece estar em CGNAT (a operadora divide o IP "
                        + "com várias casas), então conexão direta de fora não chega neste PC. "
                        + "Para funcionar: peça à operadora um IP público (sem CGNAT) ou ative o "
                        + "UPnP no roteador. Sem isso, quem está longe não consegue entrar direto.");
                // Mesmo assim mostra o endereço: se a operadora liberar ou a
                // porta for aberta na mão, é esse endereço que a pessoa usa.
                listener.onReady(publicIp, mapped ? mappedExternalPort : localPort,
                        "endereço direto (confira o aviso de CGNAT acima)");
                return;
            }

            if (!mapped) {
                listener.onProblem("O roteador não abriu a porta sozinho (UPnP desligado ou sem suporte). "
                        + "Ative o UPnP nas configurações do roteador e abra o mundo para LAN de novo, "
                        + "ou abra manualmente a porta TCP " + localPort + " apontando para este PC ("
                        + localIp + "). O endereço abaixo só funciona depois disso.");
                listener.onReady(publicIp, localPort, "endereço direto (porta ainda não aberta)");
                return;
            }

            listener.onReady(publicIp, mappedExternalPort, method);
        } catch (Exception e) {
            if (running) {
                listener.onProblem("Algo deu errado preparando a conexão direta. "
                        + "Feche o mundo, abra para LAN de novo e confira o UPnP do roteador.");
            }
        }
    }

    // ------------------------------------------------------------------
    // IP local / público
    // ------------------------------------------------------------------

    private String findLocalIp() {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(InetAddress.getByName("8.8.8.8"), 53);
            InetAddress local = socket.getLocalAddress();
            if (local instanceof Inet4Address && !local.isLoopbackAddress()) {
                return local.getHostAddress();
            }
        } catch (Exception ignored) {
        }
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String fetchPublicIp() {
        String[] services = {
                "https://api.ipify.org",
                "https://checkip.amazonaws.com",
                "https://icanhazip.com"
        };
        for (String service : services) {
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL(service).openConnection();
                connection.setConnectTimeout(4000);
                connection.setReadTimeout(4000);
                connection.setRequestProperty("User-Agent", "LANConnect");
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                    String ip = reader.readLine();
                    if (ip != null) {
                        ip = ip.trim();
                        if (ip.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return ip;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    static boolean isCgnatOrPrivate(String ip) {
        if (ip == null) return false;
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return false;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            if (a == 100 && b >= 64 && b <= 127) return true;   // CGNAT 100.64.0.0/10
            if (a == 10) return true;                            // 10.0.0.0/8
            if (a == 172 && b >= 16 && b <= 31) return true;     // 172.16.0.0/12
            if (a == 192 && b == 168) return true;               // 192.168.0.0/16
            if (a == 127 || a == 0) return true;
        } catch (NumberFormatException ignored) {
        }
        return false;
    }

    // ------------------------------------------------------------------
    // UPnP (SSDP + SOAP)
    // ------------------------------------------------------------------

    private static class UpnpService {
        final String controlUrl;
        final String serviceType;

        UpnpService(String controlUrl, String serviceType) {
            this.controlUrl = controlUrl;
            this.serviceType = serviceType;
        }
    }

    private UpnpService discoverUpnp() throws Exception {
        Set<String> locations = new LinkedHashSet<>();
        String[] searchTargets = {
                "urn:schemas-upnp-org:service:WANIPConnection:1",
                "urn:schemas-upnp-org:service:WANPPPConnection:1",
                "urn:schemas-upnp-org:device:InternetGatewayDevice:1"
        };
        try (MulticastSocket socket = new MulticastSocket()) {
            socket.setSoTimeout(1200);
            InetAddress group = InetAddress.getByName("239.255.255.250");
            for (String target : searchTargets) {
                String request = "M-SEARCH * HTTP/1.1\r\n"
                        + "HOST: 239.255.255.250:1900\r\n"
                        + "MAN: \"ssdp:discover\"\r\n"
                        + "MX: 2\r\n"
                        + "ST: " + target + "\r\n\r\n";
                byte[] data = request.getBytes(StandardCharsets.UTF_8);
                socket.send(new DatagramPacket(data, data.length, group, 1900));
            }
            long deadline = System.currentTimeMillis() + 3000;
            byte[] buffer = new byte[4096];
            while (System.currentTimeMillis() < deadline && running) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                String response = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                Matcher matcher = Pattern.compile("(?im)^LOCATION:\\s*(\\S+)").matcher(response);
                if (matcher.find()) locations.add(matcher.group(1).trim());
            }
        }
        for (String location : locations) {
            UpnpService service = parseDescription(location);
            if (service != null) return service;
        }
        return null;
    }

    private UpnpService parseDescription(String location) {
        try {
            String xml = httpGet(location);
            if (xml == null) return null;
            // Cada <service> tem serviceType e controlURL; pega o de conexão WAN.
            Matcher services = Pattern.compile("(?is)<service>(.*?)</service>").matcher(xml);
            String fallbackType = null;
            String fallbackControl = null;
            while (services.find()) {
                String block = services.group(1);
                String type = tagValue(block, "serviceType");
                String control = tagValue(block, "controlURL");
                if (type == null || control == null) continue;
                if (type.contains("WANIPConnection") || type.contains("WANPPPConnection")) {
                    return new UpnpService(resolveUrl(location, control), type);
                }
                if (fallbackType == null) {
                    fallbackType = type;
                    fallbackControl = control;
                }
            }
            if (fallbackType != null) {
                return new UpnpService(resolveUrl(location, fallbackControl), fallbackType);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String tagValue(String xml, String tag) {
        Matcher matcher = Pattern.compile("(?is)<" + tag + ">(.*?)</" + tag + ">").matcher(xml);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    private String resolveUrl(String base, String relative) throws Exception {
        return new URL(new URL(base), relative).toString();
    }

    private String httpGet(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(4000);
        try (InputStream in = connection.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String soap(UpnpService service, String action, String arguments) throws Exception {
        String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + " xmlns:u=\"" + service.serviceType + "\">"
                + arguments
                + "</u:" + action + "></s:Body></s:Envelope>";
        HttpURLConnection connection = (HttpURLConnection) new URL(service.controlUrl).openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
        connection.setRequestProperty("SOAPAction", "\"" + service.serviceType + "#" + action + "\"");
        try (OutputStream out = connection.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int status = connection.getResponseCode();
        InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        String response = stream == null ? "" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        if (status >= 400 || response.contains("Fault")) {
            throw new IllegalStateException("UPnP " + action + " recusado (" + status + ")");
        }
        return response;
    }

    private String soapGetExternalIp(UpnpService service) {
        try {
            String response = soap(service, "GetExternalIPAddress", "");
            String ip = tagValue(response, "NewExternalIPAddress");
            if (ip != null && ip.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return ip;
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Tenta mapear a mesma porta; se estiver ocupada, tenta as seguintes. */
    private int tryAddPortMapping(UpnpService service, String localIp) {
        for (int attempt = 0; attempt < 20 && running; attempt++) {
            int external = localPort + attempt;
            if (external > 65535) break;
            for (int lease : new int[]{0, 3600}) {
                try {
                    String arguments = "<NewRemoteHost></NewRemoteHost>"
                            + "<NewExternalPort>" + external + "</NewExternalPort>"
                            + "<NewProtocol>TCP</NewProtocol>"
                            + "<NewInternalPort>" + localPort + "</NewInternalPort>"
                            + "<NewInternalClient>" + localIp + "</NewInternalClient>"
                            + "<NewEnabled>1</NewEnabled>"
                            + "<NewPortMappingDescription>LAN Connect</NewPortMappingDescription>"
                            + "<NewLeaseDuration>" + lease + "</NewLeaseDuration>";
                    soap(service, "AddPortMapping", arguments);
                    return external;
                } catch (Exception ignored) {
                    // Porta ocupada ou lease recusado: tenta a próxima combinação.
                }
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------
    // NAT-PMP (reserva)
    // ------------------------------------------------------------------

    private static class NatPmpResult {
        final InetAddress gateway;
        final int externalPort;
        final String externalIp;

        NatPmpResult(InetAddress gateway, int externalPort, String externalIp) {
            this.gateway = gateway;
            this.externalPort = externalPort;
            this.externalIp = externalIp;
        }
    }

    private NatPmpResult tryNatPmp(String localIp) throws Exception {
        List<InetAddress> gateways = new ArrayList<>();
        String prefix = localIp.substring(0, localIp.lastIndexOf('.') + 1);
        gateways.add(InetAddress.getByName(prefix + "1"));
        gateways.add(InetAddress.getByName(prefix + "254"));
        for (InetAddress gateway : gateways) {
            if (!running) return null;
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setSoTimeout(2500);
                socket.connect(gateway, 5351);

                // Pede o mapeamento TCP (versão 0, opcode 1, lifetime 3600).
                byte[] request = new byte[12];
                request[0] = 0;            // versão
                request[1] = 1;            // opcode: mapear TCP
                request[4] = (byte) (localPort >> 8);
                request[5] = (byte) localPort;
                request[6] = (byte) (localPort >> 8);
                request[7] = (byte) localPort;
                request[10] = (byte) (3600 >> 8);
                request[11] = (byte) 3600;
                socket.send(new DatagramPacket(request, request.length));

                byte[] buffer = new byte[64];
                DatagramPacket responsePacket = new DatagramPacket(buffer, buffer.length);
                socket.receive(responsePacket);
                byte[] response = responsePacket.getData();
                if (responsePacket.getLength() < 16 || response[1] != (byte) 129) continue;
                int resultCode = ((response[2] & 0xFF) << 8) | (response[3] & 0xFF);
                if (resultCode != 0) continue;
                int externalPort = ((response[10] & 0xFF) << 8) | (response[11] & 0xFF);
                if (externalPort <= 0) continue;

                // IP externo (versão 0, opcode 0).
                String externalIp = null;
                try {
                    byte[] ipRequest = new byte[]{0, 0};
                    socket.send(new DatagramPacket(ipRequest, ipRequest.length));
                    DatagramPacket ipPacket = new DatagramPacket(buffer, buffer.length);
                    socket.receive(ipPacket);
                    if (ipPacket.getLength() >= 12 && buffer[1] == (byte) 128) {
                        externalIp = (buffer[8] & 0xFF) + "." + (buffer[9] & 0xFF) + "."
                                + (buffer[10] & 0xFF) + "." + (buffer[11] & 0xFF);
                    }
                } catch (Exception ignored) {
                }
                return new NatPmpResult(gateway, externalPort, externalIp);
            } catch (Exception ignored) {
                // Tenta o próximo gateway.
            }
        }
        return null;
    }

    private void deleteMapping() {
        try {
            if (controlUrl != null && serviceType != null && mappedExternalPort > 0) {
                UpnpService service = new UpnpService(controlUrl, serviceType);
                String arguments = "<NewRemoteHost></NewRemoteHost>"
                        + "<NewExternalPort>" + mappedExternalPort + "</NewExternalPort>"
                        + "<NewProtocol>TCP</NewProtocol>";
                soap(service, "DeletePortMapping", arguments);
            }
        } catch (Exception ignored) {
        }
        try {
            if (natPmpGateway != null && mappedExternalPort > 0) {
                try (DatagramSocket socket = new DatagramSocket()) {
                    socket.connect(natPmpGateway, 5351);
                    byte[] request = new byte[12];
                    request[0] = 0;
                    request[1] = 1;
                    request[4] = (byte) (localPort >> 8);
                    request[5] = (byte) localPort;
                    request[6] = (byte) (mappedExternalPort >> 8);
                    request[7] = (byte) mappedExternalPort;
                    // lifetime 0 = apagar o mapeamento
                    socket.send(new DatagramPacket(request, request.length));
                }
            }
        } catch (Exception ignored) {
        }
        mappedExternalPort = -1;
    }

    // ------------------------------------------------------------------
    // Código curto do IP, para o endereço continuar no formato Nome:porta-código
    // ------------------------------------------------------------------

    /** IP público virando código curto em base 36 (ex.: 189.12.34.56 -> "1x2y3z4"). */
    public static String encodeIp(String ip) {
        String[] parts = ip.split("\\.");
        long value = 0;
        for (String part : parts) {
            value = (value << 8) | (Long.parseLong(part) & 0xFF);
        }
        return Long.toString(value, 36);
    }

    /** Volta do código curto para o IP público; null se o código for inválido. */
    public static String decodeIp(String code) {
        try {
            long value = Long.parseLong(code.trim().toLowerCase(), 36);
            if (value < 0 || value > 0xFFFFFFFFL) return null;
            return ((value >> 24) & 0xFF) + "." + ((value >> 16) & 0xFF) + "."
                    + ((value >> 8) & 0xFF) + "." + (value & 0xFF);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}

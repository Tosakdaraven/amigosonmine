# LAN Connect (Minecraft 1.20.1 Forge)

Mod client-side que adiciona, no lado direito da tela inicial, um campo e um
botão **Conectar**.

## Como usar

1. O dono do mundo abre o mundo singleplayer e usa **Abrir para LAN**
   (Open to LAN). O jogo mostra a porta, por exemplo `20908`.
2. O amigo, com este mod instalado, digita no campo `Nome:Porta`,
   por exemplo `Jason:20908`, e clica em **Conectar**.
3. O mod escuta os anúncios LAN do Minecraft na rede local
   (multicast `224.0.2.60:4445`), encontra o mundo cujo dono e porta
   batem com o que foi digitado e conecta direto nele.

Também aceita `IP:Porta` direto, por exemplo `192.168.0.10:20908`.

> Importante: LAN só funciona na **mesma rede local** (mesmo Wi-Fi/cabo).
> Pela internet é preciso um servidor, VPN (ex.: Hamachi/Radmin) ou
> redirecionamento de porta — nesse caso use `IP:Porta`.

## Gerar o .jar pelo GitHub

1. Crie um repositório no GitHub e envie **todo o conteúdo desta pasta**
   (incluindo a pasta `.github`).
2. Vá em **Actions** → **Build mod jar** → aguarde terminar.
3. Baixe o artefato **lanconnect-jar**; dentro dele está o `.jar`.
4. Coloque o `.jar` na pasta `mods` do Minecraft Forge 1.20.1.

## Gerar o .jar no seu PC

Requer JDK 17. Na pasta do projeto:

```bash
./gradlew build
```

O `.jar` sai em `build/libs/`.

## v3.0.0 - Modo direto (sem túnel, sem relay, sem VPN)
Quem abre o mundo para LAN: o mod abre a porta no roteador sozinho (UPnP,
com NAT-PMP de reserva), descobre o IP público e mostra no chat o endereço
completo no formato Nome:porta-código (clique para copiar). O código curto no
fim carrega o IP público, porque nome de jogador sozinho não resolve
endereço na internet. Quem vai entrar cola esse endereço no campo da tela
inicial e conecta DIRETO no PC de quem hospeda, TCP de ponta a ponta, de
qualquer cidade, sem servidor no meio. Ao fechar o mundo, a porta é fechada
no roteador.

Se a internet de quem hospeda estiver em CGNAT (operadora dividindo o IP)
ou o roteador estiver com UPnP desligado, o mod avisa no chat em português
simples o que fazer: pedir IP público à operadora, ativar o UPnP ou abrir a
porta TCP manualmente no roteador. Na mesma casa, o formato antigo
Nome:Porta continua funcionando, e IP:Porta também. Os dois lados precisam
da v3.0.0.

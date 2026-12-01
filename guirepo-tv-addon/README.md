# GuiRepo TV & Esportes BR — Addon Stremio / NuvioTV

Addon unificado de **TV ao Vivo e Agenda Esportiva** no padrão Stremio, compatível com **NuvioTV**, **Nuvio Mobile/Smart TV** e **Stremio**.

Agrega em tempo real as 5 fontes de TV ao Vivo do `guirepo`:
- **BRFlix TV** (canais + agenda esportiva)
- **EmbedTV** (canais + jogos/eventos)
- **RedeCanais TV** (canais ao vivo)
- **TV a Cabo** (canais + jogos do dia)
- **Rei dos Embeds** (canais + agenda esportiva)

Cada canal é deduplicado automaticamente: ao abrir um canal (ex.: `SporTV`, `ESPN`, `Globo`, `Premiere`), o addon consulta todas as fontes em paralelo e entrega múltiplos servidores de backup na mesma tela.

## Rodar localmente (Node.js 18+)

```bash
node server.mjs
```

Manifesto disponível em:
- No PC: `http://127.0.0.1:7000/manifest.json`
- Na rede local (Android TV / celular no mesmo Wi-Fi): `http://<IP-DO-PC>:7000/manifest.json`
- No emulador MuMu (com `adb reverse tcp:7000 tcp:7000`): `http://127.0.0.1:7000/manifest.json`

## Teste rápido

```bash
npm test
```

## Deploy gratuito no Cloudflare Workers (para usar 24h sem o PC ligado)

O workflow do GitHub cria/reutiliza o namespace KV `guirepo-tv-catalog` e vincula
`CATALOG` antes de publicar. O token precisa de permissões de edição de Workers
e de Workers KV. Para deploy manual, execute `node prepare-cloudflare.mjs` com
`CLOUDFLARE_API_TOKEN` e `CLOUDFLARE_ACCOUNT_ID` definidos antes do comando abaixo.

```bash
npx wrangler deploy
```

Depois, adicione `https://<seu-worker>.workers.dev/manifest.json` na aba **Addons** do NuvioTV.

## Atualização compartilhada dos catálogos

- Agenda: a cada cinco minutos, com uma única gravação KV para todas as agendas.
- Canais: um provedor por execução, nos minutos 2, 12, 22, 32 e 42 de cada hora.
- Consultas dos usuários leem o catálogo salvo; não fazem descoberta de canais.
- As páginas de cada canal continuam sendo resolvidas apenas ao abrir suas fontes.
- Uma falha preserva os dados válidos daquele provedor e aumenta o intervalo entre
  tentativas. Uma agenda vazia válida remove eventos encerrados. Em falhas prolongadas,
  eventos sem atualização há mais de 30 minutos deixam de ser apresentados.
- O catálogo incluído no código é a reserva inicial de canais, sem tokens de vídeo.
- São 408 gravações KV programadas por dia (288 da agenda e 120 dos canais), além
  da inicialização. Leituras e tráfego de reprodução dependem do uso do addon.
- `/catalog-status` mostra contagens, última atualização e falhas por provedor.

O cache local de leituras dura um minuto. O catálogo da agenda permite cache HTTP
por dois minutos; o Nuvio precisa solicitar novamente a lista para mostrar mudanças.

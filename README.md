<div align="center">

# GuiRepo

## 🇧🇷 Repositório BR para CloudStream e NuvioTV

**Filmes, Séries, Animes, Desenhos, TV ao Vivo, Agenda Esportiva e Replays Esportivos.**

**Este repositório atende às duas plataformas: CloudStream e NuvioTV.**

Escolha abaixo as instruções do aplicativo que você utiliza.

**Deixe uma ⭐ se esse repo te ajudou!**

</div>

---

## 📺 Instalação no CloudStream

Adicione o repositório uma única vez e escolha os plugins que deseja instalar.

1. Abra **Configurações → Extensões → Adicionar repositório**.

2. Informe o shortcode **`guirepo`** ou cole a URL:

   ```text
   https://raw.githubusercontent.com/guilhermehanti/guirepo/main/builds/repo.json
   ```

3. Instale os plugins desejados.

O repositório inclui plugins de **Filmes, Séries, Animes, Desenhos, TV ao Vivo/Esportes e Replays Esportivos**.

### Footballia: configuração opcional

Para assistir aos jogos históricos do **Footballia**, é necessária uma [conta gratuita](https://footballia.net/users/sign_up).

1. Abra **Configurações → Extensões → GuiRepo → Footballia → ⚙️**.
2. Informe seu e-mail e senha do Footballia.
3. Toque em **Salvar**.

A configuração do plugin fica armazenada no aparelho e é utilizada para autenticar sua conta no Footballia.

---

## 🚀 Instalação no NuvioTV

O NuvioTV utiliza dois sistemas separados: **Plugins `.cs3`** e **Addons do protocolo Stremio**.

### Passo 1 — Filmes, Séries, Desenhos e Animes

1. Abra **Definições → Plugins → Adicionar repositório**.

2. Informe o shortcode **`guirepo`** ou cole a URL:

   ```text
   https://raw.githubusercontent.com/guilhermehanti/guirepo/main/builds/repo.json
   ```

3. Instale os plugins desejados.

### Passo 2 — TV ao Vivo e Agenda Esportiva

1. Abra **Definições → Addons → Instalar addon**.

2. Cole o manifesto do **GuiRepo TV & Esportes BR**:

   ```text
   https://guirepo-tv-addon.guirepo.workers.dev/manifest.json
   ```

3. Selecione **Instalar**.

### Passo 3 (opcional) — Replays Esportivos

O addon **GuiRepo Sports Replays** reúne:

- **WatchMMAFull:** eventos de MMA/UFC organizados como séries, com `Season 1 = Main Card` e `Season 2 = Prelims`.
- **WatchF1Full:** categorias F1, F2, F3, MotoGP, Moto2 e Moto3, com sessões organizadas como episódios.
- **Footballia:** jogos históricos e busca por times, mediante configuração de uma conta gratuita.

#### Instalação sem Footballia

Para utilizar WatchMMAFull e WatchF1Full, instale:

```text
https://guirepo-sports-addon.guirepo.workers.dev/manifest.json
```

#### Instalação com Footballia

1. Crie uma [conta gratuita no Footballia](https://footballia.net/users/sign_up).

2. No navegador do celular ou PC, abra:

   ```text
   https://guirepo-sports-addon.guirepo.workers.dev/configure
   ```

3. Informe seu e-mail e senha e selecione **Testar Login e Gerar URL**.

4. Instale a URL pessoal gerada no NuvioTV.

Você pode transferir a URL para a TV por uma destas opções:

- **QR Code:** no NuvioTV, abra **Addons → Gerir a partir do telemóvel**, leia o código com o celular e cole a URL.
- **Conta Nuvio:** utilize o painel web da sua conta para adicionar o addon e sincronizá-lo com os aparelhos vinculados, conforme os recursos disponíveis na sua versão.
- **Diretamente na TV:** abra **Definições → Addons → Instalar addon** e cole a URL.

**Mantenha essa URL privada.** Ela contém o e-mail e a senha do Footballia codificados em Base64 URL, que é reversível e não constitui criptografia. O serviço utiliza essas informações para autenticar sua conta no Footballia.

### Passo 4 (opcional) — Organização da tela inicial

Em **Addons → Reordenar catálogos iniciais**, posicione os catálogos do **GuiRepo TV & Esportes BR** e do **GuiRepo Sports Replays** como preferir.

---

## 📡 TV ao Vivo e Agenda Esportiva no NuvioTV

O addon **GuiRepo TV & Esportes BR** reúne **BRFlix TV, EmbedTV, TV a Cabo, RedeCanais TV e Rei dos Embeds**, agrupando canais e eventos com múltiplas fontes de reprodução.

Os catálogos são atualizados automaticamente no servidor. Para visualizar mudanças, pode ser necessário recarregar o catálogo ou reabrir o NuvioTV. A disponibilidade da reprodução depende dos provedores externos.

Consulte o [README do addon de TV](guirepo-tv-addon/README.md) para entender a organização das fontes, a atualização da agenda e as imagens dos eventos.

**Estas informações se referem ao addon do NuvioTV. No CloudStream, os provedores de TV são instalados como plugins individuais.**

---

## 🎬 Novos provedores de VOD

Os plugins abaixo são instalados pelo mesmo repositório `.cs3` no **CloudStream e no NuvioTV**:

| Plugin | Conteúdo e acesso |
| --- | --- |
| **Overflix** | Filmes e séries, com opções dubladas e legendadas conforme o título. |
| **Seekee** | Filmes e séries pela **busca** e por um catálogo de descoberta do TMDB. A disponibilidade das fontes é consultada ao abrir cada título. |
| **SuperAnimes / AnimesTVS** | Catálogo de animes e filmes, dublados e legendados. Arcos e temporadas separados na origem mantêm seus nomes e números de episódios. |
| **DoramasOnline** | Doramas e filmes, com opções de áudio e legendas conforme a fonte. |
| **Donghua No Sekai** | Donghuas e filmes legendados, com catálogo e episódios da origem. |
| **RIVO** | Filmes, séries e animes via TMDB, com fontes HLS em até 4K/1080p, múltiplas faixas de áudio e legendas (`f.rivo.st`). |
| **Vizer** | Filmes, séries e animes com catálogo próprio e busca TMDB, entregando MP4 direto dublado e legendado (`vizer.courses`). |

A qualidade e os idiomas variam por título e servidor. Os vídeos são abertos no player do aplicativo.

Partes das integrações foram adaptadas do [nuvio-fontes-ptbr-plugin](https://github.com/brunosoares9/nuvio-fontes-ptbr-plugin), de nathanael540 e brunosoares9, com os avisos e licenças preservados nos respectivos módulos.

---

## 🔄 Atualizações e disponibilidade

As atualizações publicadas no addon de TV são disponibilizadas no mesmo endereço de instalação. Normalmente, não é necessário remover e instalar novamente o addon.

Os plugins `.cs3` são atualizados pelo sistema de extensões do aplicativo. Confira as atualizações disponíveis no CloudStream ou NuvioTV.

A disponibilidade dos vídeos depende dos sites e servidores externos. Um canal pode aparecer no catálogo e estar temporariamente indisponível em uma ou mais fontes.

O addon possui renovação de endereços temporários nos players compatíveis. Isso não garante recuperação de falhas ou bloqueios do servidor de origem.

---


## ℹ️ Sobre o conteúdo e o funcionamento

**O GuiRepo é um agregador de fontes de terceiros para CloudStream e NuvioTV. Não é um serviço produtor ou detentor dos vídeos apresentados e não hospeda um acervo próprio de filmes, séries, episódios ou transmissões esportivas.**

O repositório distribui código de integração. Os endereços dos vídeos são obtidos de serviços externos, que controlam a publicação e a disponibilidade dessas fontes. A existência de um link no catálogo não representa declaração de titularidade, autorização de uso ou vínculo com o respectivo provedor.

Conforme a fonte, a reprodução pode ocorrer diretamente no servidor externo, pelo proxy oferecido pelo próprio site ou por rotas do addon que encaminham playlists e segmentos necessários à reprodução. Esse encaminhamento não constitui manutenção de um acervo próprio dos vídeos.

Catálogos, metadados e imagens dos eventos podem ser armazenados em cache para permitir o funcionamento das integrações e reduzir consultas repetidas. Os direitos sobre marcas, imagens e demais materiais pertencem aos respectivos titulares.

O projeto não concede licenças sobre conteúdos de terceiros.

Solicitações relacionadas ao vídeo disponibilizado na origem devem ser dirigidas ao respectivo provedor. Caso uma solicitação envolva código, metadados ou imagens presentes neste repositório ou projeto, identifique o material e sua localização para permitir a análise e as correções cabíveis.

O GuiRepo é independente e não possui vínculo oficial com CloudStream, NuvioTV ou com os provedores integrados.

---

## 📜 Licença

O **GuiRepo é disponibilizado gratuitamente**, com código aberto sob a **GNU AGPL-3.0**.

Ao redistribuir o projeto ou versões modificadas, é necessário cumprir os termos da licença, incluindo:

- **Preservar os avisos de autoria, licença e créditos existentes**, mantendo a identificação da origem no [GuiRepo](https://github.com/guilhermehanti/guirepo).
- **Identificar as modificações realizadas**, com os avisos exigidos pela licença.
- **Disponibilizar o código-fonte correspondente** aos destinatários, nas condições previstas pela AGPL.
- **Manter as versões derivadas cobertas pela AGPL-3.0**, sem retirar dos usuários os direitos concedidos pela licença.
- Ao disponibilizar uma versão modificada para interação pela rede, **oferecer aos usuários acesso gratuito ao código-fonte correspondente**, conforme a seção 13 da AGPL.

Consulte o arquivo [LICENSE](LICENSE) para os termos completos.

---

## 🤝 Créditos e relacionados

**O GuiRepo é um repositório voltado às duas plataformas: CloudStream e NuvioTV.**

O projeto nasceu como um fork do **lietrepo** e foi reformulado e ampliado com novos plugins, correções e integrações.

Para o **CloudStream**, oferece plugins `.cs3` para VOD e TV ao Vivo, Agenda Esportiva e Replays Esportivos. Para o **NuvioTV**, oferece o exato mesmo conteúdo por integrações dos plugins `.cs3` e addons dedicados para a parte de TV ao Vivo, Agenda Esportiva e Replays Esportivos.

Ao reutilizar ou redistribuir o código, preserve os créditos do **GuiRepo** e dos projetos e autores originais, conforme os avisos existentes e as respectivas licenças.

- [GuiRepo — repositório para CloudStream e NuvioTV](https://github.com/guilhermehanti/guirepo)
- [lietrepo — repositório que deu origem a esse projeto](https://github.com/lawlietbr/lietrepo)
- [CloudStream — GitHub](https://github.com/recloudstream/cloudstream)
- [Documentação do CloudStream](https://recloudstream.github.io/csdocs/)
- [NuvioTV — GitHub](https://github.com/NuvioMedia/NuvioTV)
- [NuvioTV — downloads](https://github.com/NuvioMedia/NuvioTV/releases)

# manga-dl

**Catálogo, leitor e bot do Telegram para a biblioteca do Futon.** Pesquise em várias fontes, importe seu backup e leia no navegador. No Telegram, o bot cria um tópico por obra, prepara os capítulos em paralelo e entrega os arquivos na ordem da fonte.

[Instalação](#instalação) · [Catálogo e leitor](#catálogo-e-leitor) · [Telegram](#telegram) · [MUSE](#muse) · [Desempenho](#desempenho) · [Testes](#testes) · [English](#english)

> **Vai usar o MUSE?** Programe a retomada da VM a cada **5 minutos**. Veja a [instrução pronta para o agendador](#agendar-no-muse).

| Quero… | Por onde começar |
|---|---|
| Ler e guardar arquivos no PC | Abra o catálogo local. Cada capítulo de mangá vira um `.cbz`, um ZIP de imagens em ordem. |
| Ler pelo Android com o PC desligado | Instale o [aplicativo Android experimental](android/README.md). |
| Ler no navegador do celular com o PC ligado | Use o [leitor móvel privado](#leitor-móvel-privado). |
| Recuperar favoritos e histórico | Importe o ZIP do Futon em **Meu Backup** ou envie o arquivo no privado do bot. |
| Organizar o Telegram por obra | No grupo com tópicos, faça uma busca e peça um capítulo com `/baixar 1 1`. |
| Ler novels ou montar um e-book | Abra **Novels**, escolha o idioma e a fonte e selecione os capítulos para o `.epub`. |
| Rodar sem deixar o PC ligado | Gere o pacote Linux e siga o [guia de instalação e migração](deploy/vm/LEIA-ME.md). |

Use fontes e obras que você tem autorização para acessar, baixar e compartilhar. Um grupo privado continua visível para seus membros.

## Instalação

Para compilar, use **JDK 21 ou superior**. O projeto inclui o Gradle Wrapper. A primeira compilação precisa de internet para baixar dependências. **Go 1.21+** no `PATH` ativa o auxiliar de imagens automaticamente. Para compilar só com Kotlin, acrescente `-PnoGo` ao comando do Gradle.

### Windows

```powershell
git clone https://github.com/drequeven/manga-dl.git
Set-Location manga-dl
.\gradlew.bat installDist
.\iniciar-catalogo.bat
```

Nas próximas vezes, abra `iniciar-catalogo.bat`. Repita `installDist` depois de atualizar o código.

### Linux e macOS

```bash
git clone https://github.com/drequeven/manga-dl.git
cd manga-dl
./gradlew installDist
./build/install/manga-dl/bin/manga-dl
```

O catálogo tenta abrir [127.0.0.1:8080](http://127.0.0.1:8080). Se a porta estiver ocupada, confira a URL no terminal. Encerre com `Ctrl+C`. Inicie sempre da mesma pasta para encontrar a fila e a biblioteca.

**Só catálogo** · Deixe `TELEGRAM_BOT_TOKEN` fora do ambiente desse processo. Se o token estiver definido, o bot também inicia, mesmo sem `--telegram`. Evite iniciar uma segunda cópia com o token da VM.

**Terminal interativo** · Para buscar em uma fonte e baixar CBZ sem abrir o catálogo nem o bot, use `.\build\install\manga-dl\bin\manga-dl.bat --cli` no Windows ou `./build/install/manga-dl/bin/manga-dl --cli` no Linux/macOS. Escolha idioma, fonte, título e posições como `1,3,5-8`. `todos` ou Enter na seleção de capítulos baixa a lista inteira.

## Catálogo e leitor

### Leitor móvel privado

O celular precisa apenas do navegador. No computador, mantenha o histórico e o token do mesmo bot configurados e use o [MTProto](MTProto.md) para os capítulos recuperados do grupo.

1. No Windows, abra `iniciar-mobile.bat`. No Linux, execute `./build/install/manga-dl/bin/manga-dl --mobile` com `TELEGRAM_BOT_TOKEN_FILE` definido. O serviço de leitura escuta somente em `127.0.0.1:8787`. Não inicia o bot de comandos. Para testar no PC, abra `http://127.0.0.1:8787/`.
2. Para acessar de outro aparelho, use um proxy HTTPS privado apontado para essa porta. Para um teste temporário com [Cloudflare Quick Tunnel](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/do-more-with-tunnels/trycloudflare/), abra `conectar-mobile.bat` no PC com `cloudflared` instalado. Confirme se aceita criar uma URL pública temporária intermediada pela Cloudflare. O conteúdo exige senha. Abra o endereço HTTPS terminado em `trycloudflare.com` no celular. Não encaminhe a porta 8080 do catálogo administrativo.
3. Use o login `leitor` e a senha gerada em `telegram-data/mobile-password.txt`. Proteja esse arquivo. Quem tiver a senha e o endereço pode ler a biblioteca inteira disponível pelo filtro padrão. Para trocar a senha, pare o leitor, remova apenas esse arquivo e inicie novamente. A senha é compartilhada entre os leitores. Para acesso individual em produção, coloque autenticação por usuário no proxy HTTPS.
4. Mantenha o computador e o serviço ligados durante a leitura. Encerre primeiro o túnel e depois o leitor com Ctrl+C. O endereço temporário pode mudar na próxima execução.

Use **Página** para avançar tocando nas laterais da imagem ou **Rolagem** para ler verticalmente. A última página fica salva no navegador para aquele endereço. Um novo endereço temporário não recupera esse progresso. O pré-carregamento móvel prepara até quatro capítulos com cache de 48 MiB. Ele começa desligado quando o navegador informa economia de dados. Desmarque a opção no rodapé para poupar dados. O leitor móvel não oferece alterações na fila, sincronização manual, logs, tokens ou WebDAV.

### Pré-carregamento de capítulos

No leitor de mangás, **Pré-carregar próximos 4** vem ativado. Depois que a primeira imagem aparece, o leitor prepara o início dos quatro capítulos seguintes e continua buscando as outras páginas em ordem, uma por vez. Ao passar do capítulo 1 para o 2, ele mantém o que já carregou dos capítulos 3 a 5 e inclui o 6. O rodapé mostra quantos inícios ou capítulos inteiros estão prontos.

Funciona no Telegram, nos CBZ locais e nas fontes online. O navegador mantém até 96 MiB de imagens comprimidas nesse cache temporário. Páginas que não couberem ou falharem serão solicitadas ao abrir o capítulo. Fechar o leitor libera o cache. Para economizar dados, desmarque a opção no rodapé. O navegador guarda a preferência.

### Biblioteca do Telegram

Abra **Telegram** no catálogo para buscar uma obra, selecionar o capítulo e ler as páginas já enviadas ao grupo. O histórico local de `telegram-data/state.json` identifica o dono e o grupo. Com [MTProto](MTProto.md) e o token do bot configurados, o catálogo consulta o grupo ao iniciar e a cada minuto, mesmo com a aba fechada. Ele reúne os CBZ enviados pelo mesmo bot nos tópicos. A primeira consulta pode levar vários minutos. Com o catálogo desligado, os novos envios ficam para a próxima inicialização.

A aba aberta verifica mudanças no índice e no estado local a cada 10 segundos. **Sincronizar grupo** antecipa a consulta ao Telegram. **Atualizar** só recarrega a lista local. Para manter apenas as consultas manuais, defina `MANGA_DL_AUTO_SYNC=0` no `.env` e reinicie o catálogo.

Use **Reindexar tudo** para conferir novamente arquivos antigos removidos ou editados. A sincronização normal começa depois do último ID consultado e retoma uma leitura interrompida. A [documentação do índice](INDEX.md) descreve os limites da recuperação. A fila do receptor continua separada.

- **No PC**, `iniciar-catalogo.bat` reaproveita o caminho de token salvo pelo receptor em `telegram-data/pc-token-path.txt`. Também é possível definir `TELEGRAM_BOT_TOKEN_FILE` diretamente. Use o arquivo de token para ler sem iniciar outro bot. Com o token ausente, a lista continua disponível.
- **Bot API** baixa apenas as partes necessárias, com até 20 MiB por parte e três arquivos temporários em disco. Um CBZ enviado em uma única mensagem será baixado por inteiro. Os temporários ficam em `telegram-data/reader-cache` e são excluídos no encerramento normal.
- **[MTProto](MTProto.md)** permite ler trechos de arquivos grandes usando o grupo e a mensagem. Configure `MANGA_DL_API_ID`, `MANGA_DL_API_HASH` e o Python com Telethon. Até três bots adicionais podem ajudar na leitura. O catálogo tenta a Bot API se houver identificadores disponíveis e o acesso por intervalo falhar. Os comandos de envio e o receptor de combos mantêm o fluxo anterior.
- **Leitor** aceita CBZ ZIP32, sem criptografia, com imagens armazenadas ou comprimidas por deflate, até 16 MiB por página e 4 MiB no diretório central. Os capítulos de pacotes aparecem separados.
- **[Índice e recuperação](INDEX.md)** explica a importação para SQLite e a retenção das sete últimas cópias diárias locais do estado. Proteja essa pasta e mantenha também uma cópia fora da VM.

#### WebDAV local opcional

Defina uma senha exclusiva em `MANGA_DL_DAV_PASSWORD`, reinicie o catálogo e use um cliente WebDAV em `http://127.0.0.1:8080/dav/`, usuário `manga`. Ajuste a porta conforme a inicialização. O serviço usa autenticação Basic local e fica desligado sem senha. Não o exponha à rede. A pasta plana oferece os CBZ originais em modo somente leitura, com filtro padrão de conteúdo. Cada pacote aparece uma vez e inclui todos os capítulos do arquivo original. O cliente pode consultar a lista, tamanho e intervalos de bytes. Não há suporte a gravação, bloqueio ou alteração de propriedades.

- **Meu Backup** importa o ZIP exportado pelo Futon. Reúne histórico, favoritos, categorias e progresso de leitura. A lista recupera referências às obras. Os capítulos ainda precisam estar disponíveis na fonte.
- **Catálogo (Fontes)** filtra por idioma e fonte. **Agrupar versões** cruza títulos e nomes alternativos, ignorando acentos e pontuação. Confira a edição no cartão antes de selecionar em lote. **Buscar também por** pesquisa outra grafia conhecida.
- **Filtro de conteúdo** começa em **Bloquear +18**. A filtragem depende dos dados da fonte e pode falhar. **Só classificação livre** exige `SAFE` explícito e pode ocultar todos os resultados. Trocar o filtro limpa as seleções da página e mantém a fila em andamento.
- **Leitor de mangás** prioriza o CBZ disponível localmente. Escolha rolagem vertical ou página única. Use ← e → ou A e D para virar a página e Esc para sair.
- **Novels** permite ler com tema claro, escuro ou sépia e gerar um EPUB com os capítulos escolhidos. A nova tentativa reaproveita o texto já salvo da mesma fonte.
  - **Português** inclui [NoveraNovels](https://noveranovels.com.br/explorar/), [MatchaNovels](https://matchanovels.com/pt-br/explorar), [Novel Mania](https://novelmania.com.br/novels), [Ranobeki](https://ranobeki.com/pt/) e [Webnovel](https://www.webnovel.com/pt/).
  - **Inglês** inclui [FreeWebNovel](https://freewebnovel.com/), [Hennovel Translations](https://hennoveltranslations.com/novels/sgb/), [NovelFull](https://novelfull.com/), [Ranobeki](https://ranobeki.com/en/), [Webnovel](https://www.webnovel.com/) e [WNTL](https://wntl.net/).
  - Escolha uma fonte, digite o título e clique em **Buscar**. O campo vazio mostra o catálogo ou os destaques. **Carregar mais** amplia os resultados. A Webnovel aceita também o link da obra ou seu ID. A WNTL filtra por título, autor ou gênero enquanto você digita.
  - Se a busca não encontrar a obra ou a fonte pedir verificação, use **Buscar em outra fonte** para repetir a busca pelo título. O nome pode mudar com a tradução. O aplicativo usa as páginas públicas, sem importar a sessão do navegador. A disponibilidade varia conforme a obra e a fonte.
  - Em índices divididos em páginas, escolha o número e clique em **Adicionar página**. As páginas entram em ordem e as marcações são mantidas. **Todos**, **Últimos 10** e o intervalo numérico só selecionam capítulos já listados. Ao avançar no leitor, a próxima página é carregada quando necessário.
  - **Completar com outras fontes** procura em outras fontes do mesmo idioma os números que faltam na lista e os capítulos que vêm depois do último. Antes de misturar, compara amostras do texto para confirmar que a numeração corresponde. Os capítulos acrescentados mostram a fonte de origem e entram em ordem no mesmo EPUB. A tradução e os nomes podem variar entre fontes. Se um site limitar as consultas, o download espera e continua.
  - A biblioteca separa as edições da Ranobeki por idioma. Se o site devolver a versão russa, o leitor avisa. Se o índice ficar indisponível, **Baixados** permite reabrir os capítulos salvos pelo gerador de EPUB. As fontes de novels ficam no catálogo web local.
- **Downloads** mostra progresso e permite retomar falhas. **Baixados** reúne as edições salvas em `downloads/`. Copie CBZ e EPUB para um leitor compatível no celular. **Logs** ajuda a identificar a fonte ou etapa que falhou.

| Perfil de imagem | Tratamento quando há conversão |
|---|---|
| Original | Preserva os bytes da página. |
| Compactado, padrão do bot | JPEG com qualidade 82% e largura de até 1.600 px. |
| Máxima economia | JPEG com qualidade 70% e largura de até 1.200 px. |

Imagens já compactadas ou grandes demais para uma conversão segura podem permanecer no formato original. O tamanho final varia conforme as páginas.

## Telegram

### Primeira execução

1. Crie um bot com o [BotFather](https://t.me/BotFather). Crie um supergrupo privado, ative os tópicos e dê ao bot a permissão de administrador **Gerenciar tópicos**. Confira a [permissão exigida pela API](https://core.telegram.org/bots/api#createforumtopic).
2. Forneça `TELEGRAM_BOT_TOKEN` e `MANGA_DL_OWNER_ID` ao processo pelo gerenciador de segredos ou pelo instalador da VM. O segundo valor é o ID numérico positivo do **seu usuário**, diferente do ID do grupo e do bot. Evite colocar o token no histórico do terminal, em arquivos do projeto ou em capturas de tela.
3. Com essas variáveis disponíveis, execute `.\build\install\manga-dl\bin\manga-dl.bat --telegram` no Windows ou `./build/install/manga-dl/bin/manga-dl --telegram` no Linux/macOS. Se usar o serviço da VM, inicie apenas o serviço.
4. Envie `/status` no grupo e confira se aparece `fórum=true`. O bot consulta o Telegram por conexões de saída. O catálogo fica em `127.0.0.1` e não precisa de porta pública.

Na primeira inicialização, o bot exige um dono definido antes de aceitar mensagens. Nas seguintes, pode reutilizar o ID gravado em `telegram-data/state.json`. Um ID diferente interrompe a inicialização. Só o dono pode dar comandos. Outros membros do grupo ainda podem ver os resultados e arquivos.

### Exemplo de uso no grupo

Envie **uma linha de cada vez**. Troque o título e os números pelos que aparecerem no seu chat.

```text
/fonte asura
/fontes set ASURASCANS
/buscar nome da obra
/baixar 1 1
/status
/obras
/atualizar 1 3
```

Aguarde a busca terminar antes de usar `/baixar`. O primeiro pedido cria o tópico e envia um capítulo. Confira em `/obras` qual número usar para pedir os próximos três. A atualização depende de comando. O agendamento do MUSE só cuida da disponibilidade do serviço.

O bot tenta publicar uma foto com a legenda `#MangaDLCapa` no tópico antes dos capítulos. O Telegram precisa conseguir acessar a URL da imagem fornecida pela fonte. A falta de capa não impede a entrega. Para obras antigas, use o bot que possui os registros originais de `/obras`. O comando em lote publica mensagens no grupo e respeita os filtros e limites de envio.

### Comandos

Para escolher uma obra, responda à lista de `/buscar` com `/baixar N`. No tópico da obra, `/baixar` em mensagem nova cria um combo no PC. `/backup` usa a ordem do backup. `/atualizar`, `/enviar` e `/apagar` usam os números de `/obras`.

| Comando ou exemplo | Resultado |
|---|---|
| `/start`, `/ajuda`, `/help` | Abre a ajuda. |
| `/status`, `/id` | Mostra fila, pausas e processamento, ou identifica o chat e o tópico atual. |
| `/fonte pt`, `/fonte asura` | Lista identificadores por idioma ou nome. |
| `/fontes`, `/fontes set ASURASCANS,MANGADEX` | Consulta ou substitui a lista de fontes para buscas. |
| `/fontes add MANGADEX`, `/fontes del MANGADEX`, `/fontes clear` | Adiciona, remove ou limpa a seleção. Com a lista vazia, vale o idioma. |
| `/lang pt`, `/lang en`, `/lang all` | Define idioma de busca. O padrão é `pt`. |
| `/modo`, `/modo bloquear`, `/modo livre`, `/modo tudo` | Consulta o filtro, volta ao padrão, exige `SAFE` ou desativa o filtro. |
| `/buscar título`, `/buscar título [MANGADEX]` | Pesquisa em várias fontes ou força uma fonte. Exibe até 12 grupos de resultados. |
| `/baixar 2 3`, `/baixar 2 3 fonte=MANGADEX` | Em resposta à busca, pede até três capítulos pendentes do resultado 2. A fonte indicada precisa constar nas versões encontradas. |
| `/obras` | Lista obras com tópico, fonte e quantidade de envios registrados. |
| `/capas 2` | Tenta enviar a capa da obra 2 se ainda não foi registrada. |
| `/capas pendentes` | Tenta enviar uma foto por tópico visível sem capa registrada no chat atual. |
| `/atualizar 2 todos` | Pede todos os capítulos pendentes da obra 2 no chat atual. |
| `/enviar 2 5-5` | Força novo envio da posição 5, mesmo se já foi entregue. Pode duplicar arquivos. |
| `/apagar 2`, `/apagar 2 tudo` | Tenta excluir as mensagens de arquivo da obra 2, mantendo o tópico. Com `tudo`, também retira do registro os envios cuja exclusão foi confirmada ou que já estavam ausentes. |
| `/backup`, `/backup favoritos` | Resume o backup ou lista favoritos com seus números na lista completa. |
| `/backup 4 3`, `/backup 4 5-10`, `/backup 4 todos` | Pede até três pendentes, as posições 5 a 10 ou toda a parte pendente da obra 4. |
| `/backup limpar` | Remove a importação usada pelo bot. Mantém os tópicos, o arquivo já enviado ao Telegram e o cache web. |

Nos comandos que consultam a fonte, o padrão é um capítulo. Uma faixa usa **posições a partir de 1** na lista da fonte. Se a obra começar pelo capítulo 0, ele ocupa a posição 1.

### Combos no PC

Dentro do tópico da obra, mande o comando como mensagem nova. O bot usa os envios registrados naquele tópico e mantém os originais. Responder à lista de `/buscar` continua escolhendo um resultado da pesquisa.

| No tópico | O que chega ao PC |
|---|---|
| `/baixar` | Um CBZ com todos os capítulos salvos e registrados. |
| `/baixar 20` | Até 20 capítulos ainda sem confirmação no PC. |
| `/baixar 30-50` | Do capítulo 30 ao 50, inclusive, entre os disponíveis. |
| `/baixar ultimos 10` | Os dez finais, em ordem de leitura. |
| `/baixar cancelar` | Retira o pedido que aguarda o PC. Se a montagem começou, ela pode terminar. |

A seleção usa o número no título do capítulo, depois o número registrado e por último a posição. Inclui o capítulo 0. O progresso é por tópico e conta os capítulos dos combos concluídos, inclusive faixas. O bot não acompanha a página lida no celular. Em caso de falha, repita o pedido. O PC reutiliza capítulos verificados em `downloads/.combos/` e só publica o CBZ completo na pasta da obra dentro de `downloads/`. Copie esse CBZ para o celular. Reserve espaço para o cache e o combo. `MANGA_DL_PC_DIR` muda o destino.

**Pacotes por obra.** Por padrão o bot reúne até 3 capítulos consecutivos do mesmo volume em um CBZ de até 19 MiB. Ele preserva os números e a ordem das páginas. Uma faixa como `/baixar 8-9` inclui só esses capítulos, mesmo que o arquivo também contenha o 7. O PC baixa até 4 arquivos em paralelo, busca cada pacote uma vez e confere os arquivos antes de publicar. Capítulos maiores continuam divididos em partes. Atualize o receptor antes da VM. Pedidos com pacotes usam a extensão `.pack` e ficam na fila se o receptor for antigo.

**Arquivos antigos.** Abra o privado do bot e mande `/start` uma vez. No primeiro pedido de um arquivo sem `file_id`, o bot [encaminha uma cópia silenciosa](https://core.telegram.org/bots/api#forwardmessage) ao privado do dono, registra o identificador e tenta excluir a cópia. Se falhar a limpeza, confira o privado. Arquivos apagados, protegidos contra encaminhamento ou com partes antigas acima do [limite de 20 MB](https://core.telegram.org/bots/api#getfile) podem exigir recuperação manual. O histórico depende de `telegram-data/state.json`. Arquivos avulsos enviados por outras pessoas não entram na lista.

**Recuperação em lote.** Na pasta de trabalho que contém `telegram-data/state.json`, use o lançador `build/install/manga-dl/bin/manga-dl.bat --indexar-telegram` no Windows ou `bin/manga-dl --indexar-telegram` na VM. A simulação conta os documentos sem identificador local no grupo atual, respeitando o filtro. Na VM, aguarde a sincronização do índice do PC e defina `MANGA_DL_PC_QUEUE` também no terminal do comando. Para recuperar, pare o bot e acrescente `--confirmar` ao comando com `TELEGRAM_BOT_TOKEN` ou `TELEGRAM_BOT_TOKEN_FILE` configurado. O comando confirmado reaproveita os identificadores da pasta sincronizada. Só os documentos que faltarem nos dois lados passam pelo privado. Os identificadores ficam salvos a cada confirmação, sem avançar o progresso de leitura. Se interromper, confira o privado e repita para recuperar apenas os documentos restantes.

**Bot no próprio Windows.** Sem `MANGA_DL_PC_QUEUE`, o bot monta os combos diretamente no computador. No Linux, defina explicitamente `MANGA_DL_PC_DIR` para gravar na própria máquina ou em um disco montado.

**Bot no MUSE e receptor no Windows.** Só a VM recebe comandos. O receptor lê pedidos e baixa os documentos do Telegram diretamente para o PC. Ao iniciar, o receptor também disponibiliza na pasta o índice de arquivos recuperados neste PC. Pedidos, confirmações e índice são criptografados. A VM aproveita as referências do mesmo dono, tópico, mensagem e tamanho quando o índice já está sincronizado. Use uma pasta privada, vazia e exclusiva com sincronização nos dois sentidos.

1. Atualize o bot na VM preservando o estado. Dê ao serviço acesso de leitura e escrita à pasta sincronizada. Defina `MANGA_DL_PC_QUEUE` no ambiente do serviço com o caminho local da VM, por exemplo `MANGA_DL_PC_QUEUE=/mnt/drive/MangaDL-Fila` em `/etc/manga-dl.env`. A pasta precisa estar montada e acessível para o usuário do serviço. Reinicie o serviço atualizado.
2. No Windows, defina `MANGA_DL_PC_QUEUE` para a mesma pasta no PC. O lançador usa `G:\Meu Drive\MangaDL-Fila` por padrão se o Drive estiver nessa unidade. Use o mesmo token por `TELEGRAM_BOT_TOKEN` ou `TELEGRAM_BOT_TOKEN_FILE`, caminho de um arquivo privado fora do projeto. Não coloque o token na pasta sincronizada.
3. Rode `iniciar-receptor.bat` no Windows. O modo `--receber-pc` dispensa catálogo e nunca usa `getUpdates`. Para fazer uma única verificação, use `iniciar-receptor.bat --uma-vez`. Deixe o receptor aberto para processar novos pedidos. Se o PC estiver desligado, o pedido aguarda a próxima execução.
4. Peça `/baixar 1` no tópico. Confira o CBZ na pasta da obra e a confirmação no Telegram. `/status` informa quantos combos aguardam o PC. Em caso de espera prolongada, verifique a sincronização, o token e o receptor. Retire o pedido com `/baixar cancelar` antes de mudar a pasta.

### Backup na prática

Envie o `.zip` ou `.bk` em formato ZIP **no privado do bot**. A [API hospedada do Telegram](https://core.telegram.org/bots/api#getfile) limita o download pelo bot a 20 MB. Para arquivos maiores, use o catálogo local. A importação no catálogo, por si só, não atualiza a lista do bot.

O bot ordena pelo registro mais recente do histórico ou dos favoritos. Uma nova importação válida substitui a anterior e atualiza também o cache do catálogo. Para criar o tópico no grupo, envie o comando `/backup N 1` **no grupo**. O bot tenta a fonte salva e pode recorrer a versões equivalentes da última busca no mesmo chat. A lista de fontes de pesquisa não restringe a origem registrada no backup.

## MUSE

**Recomendo rodar o bot no MUSE.** Na minha experiência, o bot roda extremamente rápido por lá. Para retomar a execução quando a VM dorme, use um **cronograma de 5 em 5 minutos no próprio MUSE**, com uma ação que consiga acordar a máquina. Uma tarefa agendada apenas dentro da VM suspensa não consegue acordá-la.

### Instalar uma vez

1. Na raiz do projeto, gere o pacote com `./gradlew test vmPortable` no Linux ou `.\gradlew.bat test vmPortable` no Windows. Envie apenas `build/manga-dl-vm-portable.tar.gz` à VM. Com Go instalado na compilação, o pacote inclui os auxiliares Linux x86-64 e ARM64.
2. Na VM Linux com `systemd`, execute o bloco abaixo na pasta do pacote. O instalador pede o ID do dono e lê o token sem exibi-lo. Ele preserva a configuração existente. Se já houver um bot em produção, siga primeiro a [migração com a fila intacta](deploy/vm/LEIA-ME.md#se-já-existe-uma-vm-rodando).
3. Ative o serviço uma vez, com a instância antiga desligada. Confirme `active` e teste `/status` no Telegram.

```bash
pasta=$(mktemp -d)
tar -xzf manga-dl-vm-portable.tar.gz -C "$pasta"
sudo bash "$pasta/manga-dl/deploy/vm/instalar-vm.sh"
sudo systemctl enable --now manga-dl
systemctl is-active manga-dl
```

O instalador usa Java 21+ e `systemd`. Em ambientes sem `systemd`, use o executável `build/install/manga-dl/bin/manga-dl --telegram` com Java 21+, diretório de trabalho persistente e um supervisor que mantenha uma única instância. O comando de verificação abaixo vale para a instalação com `systemd`.

### Agendar no MUSE

Use o intervalo de **5 minutos**. Se o agendador aceitar cron de cinco campos, a expressão é `*/5 * * * *`. O exemplo a seguir pode ser colado na tarefa externa do MUSE.

> A cada 5 minutos, acorde a VM do manga-dl se estiver suspensa. Verifique o serviço manga-dl. Se estiver ativo, deixe-o rodando. Se estiver habilitado e parado, inicie-o uma vez e confirme o resultado. Se estiver desabilitado, respeite a pausa. Em caso de erro, informe o estado sem exibir segredos. Preserve a fila e os dados. Não reinstale o programa nem abra uma segunda instância.

Depois de acordar a VM, a tarefa pode executar esta verificação. O usuário da tarefa precisa de autorização para iniciar esse serviço sem interação.

```bash
set -eu
if ! systemctl is-active --quiet manga-dl.service; then
  systemctl is-enabled --quiet manga-dl.service || exit 0
  sudo -n systemctl start manga-dl.service
fi
systemctl is-active manga-dl.service
```

Confirme duas execuções consecutivas no histórico do agendador e consulte `/status`. Para manutenção, pause o cronograma e use `sudo systemctl disable --now manga-dl`. Retome com `sudo systemctl enable --now manga-dl` e reative o cronograma. O serviço tenta reiniciar após 10 segundos se o processo cair enquanto a VM está ligada.

## Desempenho

O Kotlin cuida das fontes, cookies, fila, conversões, EPUB e Telegram. O auxiliar Go inspeciona JPEG e WebP para poupar reconversões. Em uma CPU lógica, ele também monta os CBZ por padrão. Nas demais máquinas, o Kotlin monta os arquivos. O Kotlin verifica o conteúdo e assume o processamento se o auxiliar falhar.

| Recurso | Padrão | Variável de ambiente |
|---|---:|---|
| Obras simultâneas | 4 | `MANGA_DL_JOB_PARALLEL` |
| Obras simultâneas por fonte | 2 | `MANGA_DL_JOBS_PER_SOURCE` |
| Capítulos por obra | 2 | `MANGA_DL_CHAPTER_PARALLEL` |
| Transferências de páginas no total | 8 | `MANGA_DL_PAGE_PARALLEL` |
| Transferências por servidor e por fonte | 2 | `MANGA_DL_HOST_PARALLEL` |
| Conversões de imagem | 1 | `MANGA_DL_CONVERT_PARALLEL` |
| Buscas simultâneas entre fontes do bot | 10 | `MANGA_DL_SEARCH_PARALLEL` |
| Capítulos na janela por obra, incluindo o atual | 5 | `MANGA_DL_AHEAD_CHAPTERS` |
| Referência para frear a preparação antecipada | 256 MiB | `MANGA_DL_AHEAD_MIB` |
| Espaço livre reservado | 384 MiB | `MANGA_DL_MIN_FREE_MIB` |
| Capítulos por CBZ do Telegram | 3 | `MANGA_DL_TG_BUNDLE_CHAPTERS` |
| Downloads simultâneos do Telegram no PC | 4 | `MANGA_DL_PC_DOWNLOAD_PARALLEL` |
| Envios simultâneos entre obras | 2 | `MANGA_DL_TG_UPLOAD_PARALLEL` |
| Operações por minuto no grupo inteiro | 19 | `MANGA_DL_TG_PER_MINUTE` |

- **Memória.** Os lançadores reservam de 32 a 384 MiB para o heap do Java. A RAM total inclui também buffers, bibliotecas e o auxiliar. Em uma VM pequena, comece com uma obra, um capítulo por obra e duas páginas no total. `MANGA_DL_GO=0` desliga o auxiliar. `MANGA_DL_GO_CBZ=1` ou `0` escolhe Go ou Kotlin para montar os CBZ.
- **Rede.** Todos os tópicos do grupo compartilham o intervalo mínimo de 3,158 segundos. As respostas, edições e criações de tópico também contam. O bot aguarda `retry_after` em respostas 429 do Telegram. Se uma fonte devolver 429, o downloader reduz pela metade o limite de concorrência daquela fonte e do servidor, salva o aprendizado em `telegram-data/parallel.json` e começa pelo limite aprendido na próxima execução. Para esquecer esses limites, pare o bot e remova esse arquivo. Consulte os [limites oficiais](https://core.telegram.org/bots/faq#my-bot-is-hitting-limits-how-do-i-avoid-this).
- **Entrega.** Novos envios acima de 19 MiB usam partes de até 19 MiB. O receptor junta as partes em ordem. Entregas já iniciadas mantêm a divisão original. A fila registra cada confirmação e remove o CBZ temporário depois de concluir a entrega. Após uma queda durante o envio, o bot repete automaticamente a parte incerta ao retomar. O Telegram pode ter aceitado a tentativa anterior; nesse caso pode haver uma cópia duplicada.

Uma fonte pode ocupar até duas vagas de obra. A terceira obra dessa fonte aguarda sem reservar uma vaga global. Fontes diferentes que usam o mesmo servidor compartilham o teto de duas transferências de páginas nele. O comando `/status` mostra as fontes das obras ativas e a quantidade de pedidos na fila. O comando `/baixar` dentro de um tópico usa o Telegram e continua com limite próprio.

Para seis fontes independentes, é possível testar até seis obras e doze páginas com `MANGA_DL_JOB_PARALLEL=6` e `MANGA_DL_PAGE_PARALLEL=12`. Acompanhe memória e disco. Para voltar aos limites globais anteriores, use 2 e 4 respectivamente.

### Medições no PC

No teste local de 29/12/2026, quatro servidores independentes entregaram 96 páginas de oito capítulos. Com espera simulada de 120 ms por página, o tempo médio de duas execuções caiu de 5,46 s para 3,65 s (33% menos tempo). A fila chegou a oito transferências, com no máximo duas por servidor. Quando as quatro fontes usaram um servidor comum, o pico ficou em duas. A comparação inclui a gravação dos CBZ. As páginas conferiram em ordem, tamanho e CRC. Os tempos de sites reais e de envio ao Telegram dependem da conexão.

Com apenas duas fontes independentes, o pico já era de quatro transferências e permaneceu igual. Em duas rodadas com 96 páginas distribuídas entre quatro obras, o tempo médio passou de 4,97 s para 4,88 s. O ganho expressivo depende de ter mais fontes e servidores disponíveis ao mesmo tempo.

Em 27/12/2026, o mesmo lote de **6 capítulos e 134 páginas** passou por um servidor local com espera simulada de 120 ms por página. Cada tempo é a média de duas execuções, com duas conexões por servidor. A memória é o maior pico observado de Java e Go na versão paralela.

| Distribuição do lote | Antes | Com paralelismo | Pico com paralelismo |
|---|---:|---:|---:|
| 1 obra | 18,69 s | 14,85 s | 136,9 MiB |
| 2 obras | 14,91 s | 13,21 s | 135,5 MiB |

As 134 páginas conferiram em tamanho e CRC, a verificação de integridade do ZIP. O relógio parou na conferência dos arquivos. O tempo de envio ao Telegram e o desempenho no MUSE dependem do ambiente. [Método e resultados completos](deploy/vm/LEIA-ME.md#resultado-no-pc-em-27122026).

### Outras medições

- **Processamento híbrido no PC.** Em outro teste, com seis capítulos e 134 páginas já compactadas, a mediana de três execuções caiu de 24,98 s em Kotlin para 7,73 s com o auxiliar Go. O pico de memória passou de 452 MiB para 145 MiB. As duas versões produziram 91,53 MiB. Esse teste isolou o processamento local das imagens.
- **Envio real ao Telegram.** Uma versão anterior enviou um CBZ sintético de 19,18 MiB com oito páginas em 42,5 s. O pico de memória do processo separado foi de 334 MiB. A entrega e a limpeza foram confirmadas. O teste foi feito antes da integração com Go.

## Testes

**74 testes passaram em 29/12/2026**, no Windows com JDK 25, Go e Node.js. As requisições de integração usam um servidor local e respostas simuladas do Telegram. A suíte não precisa do token real.

| Suíte | Passaram | O que foi verificado |
|---|---:|---|
| Kotlin / JUnit | 65 | Dono obrigatório, rejeição de comandos de terceiros, ZIP alheio ao Futon, tópicos, fila por fonte, servidores compartilhados, respostas 429, ordem, retomada de partes, envio incerto, pouco disco, falha de gravação, CBZ, combos de tópicos, fila protegida, pacotes, seleção parcial, transferências simultâneas, migração e retomada no PC, cache de EPUB, busca, paginação, idiomas, capítulos públicos, capas de EPUB, rejeição de prévias e retorno ao Kotlin |
| Go | 4 | Decisões sobre JPEG e WebP, conteúdo e ordem do CBZ, falha sem publicar arquivo parcial |
| JavaScript / Node | 5 | Nomes alternativos, acentos, duplicatas, homônimos, fontes e idiomas na biblioteca e ordem de seleção entre páginas |

Para repetir, use os comandos abaixo. No Windows, troque `./gradlew` por `.\gradlew.bat`. Com Go instalado, o Gradle já executa a suíte Go. O segundo comando permite conferir cada caso separadamente. Para os testes completos, use Go, Node.js e Bash.

```bash
./gradlew test
go -C worker test -v ./...
node --test src/test/js/catalog.test.cjs
bash -n deploy/vm/instalar-vm.sh
```

### Testes reais anteriores

Em 27/12/2026, foram testados a importação de um backup do Futon, a criação de tópicos, a entrega de CBZ e a limpeza de temporários no Telegram. O resultado das fontes é um registro daquele dia. Uma fonte pode parar de funcionar ou mudar de domínio.

| Fonte | Resultado observado |
|---|---|
| `ASURASCANS` | Busca, listagem de capítulos, download e envio no Telegram funcionaram. A busca foi mais precisa com o título completo. |
| `MANGADEX` | Busca funcionou. Download pendente de validação. |
| `MANGABALL_PTBR` | Busca funcionou. A consulta de detalhes retornou HTTP 403. |
| `COMICK_FUN` | A consulta de teste voltou sem resultados. |

Nesta revisão, foram verificados os testes locais e a sintaxe do instalador. O exemplo de verificação do MUSE também passou em cinco cenários simulados. Ele preservou o serviço ativo, iniciou o habilitado que estava parado uma única vez, respeitou a desativação, sinalizou falha na partida e deixou intacto um processo ativo com início automático desligado.

A instalação limpa em Linux, a execução dos binários nas duas arquiteturas, o agendamento no MUSE e um novo envio pelo Telegram ainda precisam de validação no ambiente de destino.

## Segurança e recuperação

- **Segredos.** O instalador guarda o token em `/etc/manga-dl.env` com permissão `600`. Mantenha o catálogo local, que não tem login, fora da internet. Não publique backups, tokens, convites, IDs de chat, capturas da biblioteca nem logs sem revisão.
- **Estado.** Guarde juntos `telegram-data/` e `downloads/`, incluindo arquivos ocultos e datas. O primeiro guarda dono, tópicos, fontes, entregas, pausas e limites de concorrência aprendidos. O segundo contém a biblioteca, a fila e os temporários em `.telegram/`. O catálogo mantém também `futon-backup-cache.json`. O arquivo `logs/manga-dl.log` pode conter títulos e erros das fontes.
- **Pacote.** Compartilhe apenas o resultado de `vmPortable`. A tarefa `vmPackage` e a opção `-ComEstado` incluem dados pessoais e não levam a fila inteira. Para migrar, siga o [guia da VM](deploy/vm/LEIA-ME.md).
- **Recuperação.** Depois de uma interrupção, o bot verifica os trabalhos ativos e as partes já confirmadas. Em uma falha definitiva, corrija a causa e use `/atualizar N todos`. Se a fonte recusar acesso, tente uma edição autorizada disponível. Em caso de conflito de consulta ao Telegram, confirme que só uma instância usa o token.

## English

**manga-dl** is a local web catalog, reader and Telegram bot for Futon backups. Search by source or language, group alternate titles, read downloaded chapters, queue CBZ files or export public chapters to EPUB from nine novel catalogs in English and Portuguese. The interactive CLI downloads manga from one source at a time.

1. Install JDK 21+ and optionally Go 1.21+. Run `./gradlew installDist` on Linux/macOS or `.\gradlew.bat installDist` on Windows.
2. Run `./build/install/manga-dl/bin/manga-dl` or `iniciar-catalogo.bat` for the local catalog. Leave `TELEGRAM_BOT_TOKEN` unset for web-only use. Use `--cli` for the interactive terminal.
3. For Telegram, provide `TELEGRAM_BOT_TOKEN` and your numeric `MANGA_DL_OWNER_ID` securely. Give the bot permission to manage topics in a private forum group. Start one instance with `--telegram`, then try `/status`, `/buscar title` and `/baixar 1 1` in the group.
4. For Linux, build `./gradlew test vmPortable`. The [deployment guide](deploy/vm/LEIA-ME.md) covers installation, migration and recovery. Keep the private state and logs out of Git.
5. On [MUSE](#muse), use an external five-minute wake schedule. Only start an enabled, inactive service. The speed recommendation reflects personal use. The [measurements](#medições-no-pc) are local tests without Telegram upload time.

## Créditos e licença

O projeto usa [kotatsu-parsers-redo](https://github.com/Kotatsu-Redo/kotatsu-parsers-redo), integra o formato de backup do [Futon](https://github.com/AppFuton/Futon) e oferece leitura de novels das [fontes listadas acima](#catálogo-e-leitor). O projeto mantém a licença [GPL-3.0](https://www.gnu.org/licenses/gpl-3.0.html).

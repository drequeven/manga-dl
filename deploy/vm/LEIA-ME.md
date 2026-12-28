# manga-dl no Telegram e na VM

O bot recebe comandos do dono, busca as obras, prepara CBZ em paralelo e envia os capítulos na ordem de leitura. O guia de migração está na seção **Gerar e instalar o pacote limpo**.

## MUSE

Recomendo o MUSE pela velocidade que observei na minha VM. Para essa configuração, programe o agendador externo do MUSE para acordar a VM a cada **5 minutos** (`*/5 * * * *` em cron de cinco campos). Uma tarefa dentro de uma VM suspensa só roda depois que ela acordar.

Depois de acordar a VM, confira o serviço. Este exemplo vale para a instalação com systemd e exige autorização para iniciar o serviço sem interação.

```bash
set -eu
if ! systemctl is-active --quiet manga-dl.service; then
  systemctl is-enabled --quiet manga-dl.service || exit 0
  sudo -n systemctl start manga-dl.service
fi
systemctl is-active manga-dl.service
```

O cronograma mantém o serviço disponível. Para pedir capítulos novos, use `/atualizar`. Pause o cronograma antes de qualquer manutenção, migração ou restauração. Mantenha uma instância por token.

## Comandos no Telegram

| Comando | O que faz |
|---|---|
| `/buscar nome da obra` | Procura nas fontes liberadas (ou no idioma padrão, se não houver lista) |
| `/baixar N [qtd]` | Usa o resultado N da última busca do chat, cria ou reutiliza o tópico e baixa a quantidade pedida de capítulos pendentes. Exemplos de uso incluem `/baixar 1 5`, `/baixar 1 todos`, `/baixar 1 3 fonte=ASURASCANS` |
| `/obras` | Lista as obras com tópico e o número de cada uma |
| `/atualizar N [qtd\|todos]` | Continua a obra N de onde parou (pega capítulos novos) |
| `/enviar N [qtd\|todos]` | Baixa de novo e reenvia no tópico da obra N |
| `/apagar N` | Apaga as mensagens de arquivo do tópico N (o tópico continua) |
| `/backup` | Resumo do backup do Futon importado (manda o `.zip`/`.bk` do Futon no chat pra importar) |
| `/backup N [qtd\|todos]` | Cria o tópico e baixa a obra N do backup (mais recentes primeiro). Ex: `/backup 1 3`, `/backup 1 5-10`, `/backup 1 todos` |
| `/backup favoritos` | Lista as favoritas com o número delas no `/backup` · `/backup limpar` apaga o backup importado |
| `/fontes` | Mostra a lista de fontes liberadas |
| `/fontes set A,B` · `/fontes add A` · `/fontes del A` · `/fontes clear` | Define/edita a lista de fontes liberadas |
| `/fonte pt` ou `/fonte asura` | Lista fontes disponíveis (o nome exato aparece aqui) |
| `/modo` · `/modo tudo` · `/modo livre` | Filtro +18 (padrão: bloquear) |
| `/lang pt` · `/lang all` | Idioma das fontes quando não há lista liberada |
| `/status` | Downloads em andamento e modo de processamento das páginas |

O bot exige o ID do dono na primeira execução. Só esse usuário envia comandos. Importe o backup no privado e peça os capítulos no grupo que deve recebê-los. Use `/status` para verificar o fórum. `/id` indica o chat e o tópico, e `/ajuda` lista os comandos.

Uma faixa usa a posição na lista da fonte, começando em 1. Sem quantidade, o padrão é um capítulo. `/apagar N` mantém o registro dos envios. `/apagar N tudo` também retira do registro os envios removidos ou já ausentes.

## Fontes liberadas

A lista fica em `telegram-data/fontes.txt`, uma por linha (nome ou título, com `#` para comentários). Também dá pra usar `/fontes set ...`. Lista vazia = busca por idioma (padrão `pt`).

Testadas em 27/12/2026:

| Fonte | Resultado |
|---|---|
| `ASURASCANS` (AsuraComic) | Busca, listagem de 201 capítulos, download e envio de amostra confirmados |
| `MANGADEX` | Busca OK (até o momento sem teste de download) |
| `MANGABALL_PTBR` | Busca OK, mas detalhes deram 403 no momento do teste |
| `COMICK_FUN` | Busca voltou vazia no teste |

No teste com a AsuraScans, o título completo funcionou melhor que a primeira palavra.

## Backup do Futon

Mande o arquivo de backup do Futon (`.zip` ou `.bk`) no privado do bot. O arquivo precisa ser um ZIP com histórico ou favoritos. O bot baixa, lê histórico + favoritos e guarda em `telegram-data/backup-futon.json` (não apaga o backup original). Depois use `/backup` pra ver o resumo, `/backup favoritos` pra ver as favoritas e `/backup N [qtd|todos]` pra criar o tópico e baixar a obra N.

- A ordem do `/backup` considera as datas do histórico e dos favoritos, das mais recentes para as mais antigas.
- Na importação o bot grava `telegram-data/backup-futon.json` (sobrepõe o backup importado anterior). A importação também atualiza o cache web `futon-backup-cache.json`. Documentos de terceiros são ignorados.
- Backup no Telegram é limitado a 20 MB por arquivo pelo próprio Telegram. Para um backup maior use o catálogo local. A importação feita no catálogo não alimenta a lista do bot.
- A obra é baixada pela fonte salva no backup (`source` do Futon). Se ela falhar, o bot tenta a versão equivalente da mesma obra que esteja no último `/buscar`.
- O número em `/backup` identifica a obra na importação. Em `/obras`, ele identifica a obra que já tem tópico.

## Fila e envios

O bot prepara até duas obras e dois capítulos de cada vez por obra. Os capítulos prontos aguardam a vez no próprio tópico. Uma falha interrompe a sequência daquela obra para não deixar um buraco na leitura. O comando `/status` mostra a fila, o progresso das páginas, as pausas e os limites ativos.

- Os temporários do Telegram ficam em `downloads/.telegram/`. Os CBZ da biblioteca local ficam separados.
- O bot confere o CBZ antes de publicá-lo. Acima de 49 MiB, ele lê partes de 45 MiB diretamente do original. Para juntar as partes, concatene os arquivos em ordem numérica.
- Cada parte tem confirmação própria. Depois de uma interrupção, o bot retoma os trabalhos ativos do Telegram e ignora as partes confirmadas. Para uma falha definitiva, resolva a causa e use `/atualizar N todos` ou repita a faixa pedida. Se o resultado do envio for incerto, confira o tópico antes de usar `/enviar N 5-5` para repetir, por exemplo, a posição 5. Um reenvio explícito recomeça o capítulo.
- O bot apaga o CBZ temporário só após gravar todos os IDs e atualizar a fila. Não edite os CBZ pendentes no disco. Preserve os horários dos arquivos durante uma migração.
- O grupo inteiro compartilha o limite de 18 operações em qualquer janela de 60 s e 3,4 s de intervalo mínimo. Respostas, edições, abertura de tópicos e partes consomem esse orçamento. O bot grava as pausas em `telegram-data/rate.json` e respeita `retry_after` mesmo se passar de 35 s. Não há envios pagos. Veja os [limites do Telegram](https://core.telegram.org/bots/faq#my-bot-is-hitting-limits-how-do-i-avoid-this) e [parâmetros de espera](https://core.telegram.org/bots/api#responseparameters).

## Recursos da VM

Estes são os padrões em instalações novas. Para alterar um deles, edite a linha correspondente em `/etc/manga-dl.env` e reinicie o serviço depois que os envios terminarem. Mantenha as credenciais existentes.

```ini
MANGA_DL_SEARCH_PARALLEL=10
MANGA_DL_JOB_PARALLEL=2
MANGA_DL_CHAPTER_PARALLEL=2
MANGA_DL_PAGE_PARALLEL=4
MANGA_DL_HOST_PARALLEL=2
MANGA_DL_CONVERT_PARALLEL=1
MANGA_DL_AHEAD_CHAPTERS=3
MANGA_DL_AHEAD_MIB=256
MANGA_DL_MIN_FREE_MIB=384
MANGA_DL_TG_UPLOAD_PARALLEL=1
MANGA_DL_TG_PER_MINUTE=18
```

- O teto global de rede vale para as transferências de páginas. A fonte e o servidor têm limites próprios. Após um 429 da fonte, o bot aguarda o prazo de `Retry-After` e reduz a concorrência nela por um minuto. A busca usa `MANGA_DL_SEARCH_PARALLEL` separadamente.
- Para uma VM pequena, comece com uma obra, um capítulo, duas páginas globais e dois capítulos na janela. Mantenha uma conversão e um envio. O heap do Java vai de 32 a 384 MiB. Reserve RAM adicional para o sistema, bibliotecas nativas, Go e buffers.
- A janela por obra inclui o capítulo atual. O limite em MiB freia a antecipação com base nos CBZ em fila e nos temporários da obra. É um limite de admissão. Transferências já iniciadas e o capítulo necessário para avançar podem excedê-lo. Com espaço insuficiente, o cache fica disponível para retomar.
- Ajuste uma variável por vez e compare capítulos entregues por hora, erros, RAM e disco. Só aumente as conexões se a fonte permitir. Para uploads demorados, teste até dois envios em tópicos distintos com o mesmo orçamento por grupo. Subir o limite de rede não acelera um grupo que já atingiu o teto de mensagens.
- O pacote híbrido traz Go para Linux x86-64 e ARM64. O auxiliar verifica imagens e, em uma CPU lógica, também monta os CBZ. Com mais CPUs, o Kotlin monta os CBZ por padrão. Use `MANGA_DL_GO_CBZ=1` ou `0` para forçar a escolha. O Kotlin verifica os arquivos e assume as tarefas se o auxiliar falhar. A VM precisa de Java 21 ou superior e systemd. Não precisa de Go.

## Gerar e instalar o pacote limpo

No Windows, execute `.\gradlew.bat test installDist vmPortable` ou `.\deploy\vm\preparar-pacote.ps1` na raiz. No Linux, use `./gradlew test installDist vmPortable`. O build com Go 1.21+ no PATH cria os dois auxiliares. O parâmetro `-PnoGo` gera a distribuição apenas em Kotlin.

Envie à nova VM somente `build/manga-dl-vm-portable.tar.gz`. Esse arquivo contém o programa e o guia. A tarefa antiga `vmPackage` e a opção `-ComEstado` incluem dados privados do computador, sem a fila completa. Nunca as use para substituir o estado mais recente de outra VM.

### Se já existe uma VM rodando

1. Confira se o MUSE modificou a versão que está em produção. Incorpore as mudanças relevantes antes de trocar o programa.
2. Aguarde os envios terminarem. Pause o agendador do MUSE. Na VM antiga, pare e desative o bot com `sudo systemctl disable --now manga-dl`. Verifique com `systemctl is-active manga-dl`. Deve aparecer `inactive`.
3. Faça uma cópia privada de `/opt/manga-dl/telegram-data/`, `/opt/manga-dl/downloads/` (incluindo arquivos ocultos), `/etc/manga-dl.env` e da versão em uso. Se precisar do cache do catálogo, preserve também `/opt/manga-dl/futon-backup-cache.json`. O arquivo de ambiente contém o token. Guarde-o com permissão 600. Não envie esses dados no chat, no repositório ou no pacote distribuível.
4. Se for outra VM, transfira os dados por conexão privada para os mesmos caminhos, mantendo permissões e datas. Restaure a fila e o estado juntos. Se for a mesma VM, deixe-os no lugar. O instalador preserva os dados e o arquivo de ambiente.
5. Mantenha uma única instância ativa por token. Deixe a VM antiga desligada durante a partida da nova.

### Na VM de destino

Na pasta que contém o pacote, extraia em uma pasta nova e execute o instalador.

```bash
pasta=$(mktemp -d)
tar -xzf manga-dl-vm-portable.tar.gz -C "$pasta"
sudo bash "$pasta/manga-dl/deploy/vm/instalar-vm.sh"
```

Em uma instalação vazia, o instalador pede seu ID de usuário do Telegram (`MANGA_DL_OWNER_ID`) e o token em entrada oculta (`TELEGRAM_BOT_TOKEN`). Se o ID informado divergir do salvo, o bot interrompe a inicialização. No grupo com tópicos, o bot precisa da permissão para gerenciá-los. O catálogo web escuta em `127.0.0.1`. A instalação prepara o serviço sem iniciá-lo. Depois de confirmar que a instância antiga parou, execute na nova VM.

```bash
sudo systemctl enable --now manga-dl
sudo systemctl is-active manga-dl
```

Confira `/status`, `/obras` e `/backup` antes de pedir novos capítulos. Se usar MUSE, ative o cronograma na VM de destino e confira duas execuções. Os logs ficam em `/opt/manga-dl/logs/`.

### Voltar à versão anterior

Pause o agendador e desative a nova instância com `sudo systemctl disable --now manga-dl`. Para voltar à VM antiga, reative apenas o serviço antigo. Na mesma VM, o instalador guarda `bin`, `lib` e a unidade systemd anterior em `/opt/manga-dl/versao-AAAAMMDD-HHMMSS/`. Com o serviço parado, guarde a versão atual separadamente, recoloque os diretórios e a unidade antigos e rode `sudo systemctl daemon-reload`. Confira as mensagens enviadas depois da migração antes de restaurar qualquer cópia antiga da fila, para evitar envios duplicados.

### Validação local

Os testes de integração usam um servidor de páginas em loopback, um Telegram simulado e um relógio controlado. Para repeti-los, rode `./gradlew test`, `go -C worker test ./...` e `node --test src/test/js/catalog.test.cjs`. A suíte usa dados de teste e dispensa token e conta reais.

#### Resultado no PC em 27/12/2026

Foram seis CBZ com as mesmas 134 páginas em cada execução. O servidor local simulou 120 ms de espera por página. A tabela usa a média de duas rodadas por configuração e o maior pico amostrado. A linha com duas obras divide os mesmos seis capítulos. Os tempos vão do início do processo até a conferência dos arquivos, sem envio externo.

| Cenário | Tempo médio | Capítulos/h estimados | Pico Java + Go | CPU média por lote | Pico de arquivos |
|---|---:|---:|---:|---:|---:|
| 1 obra anterior | 18,69 s | 1.156 | 127,4 MiB | 16,41 s | 105,2 MiB |
| 1 obra atual | 14,85 s | 1.455 | 136,9 MiB | 17,75 s | 120,7 MiB |
| 2 obras anteriores | 14,91 s | 1.449 | 131,1 MiB | 17,42 s | 107,7 MiB |
| 2 obras atuais | 13,21 s | 1.636 | 135,5 MiB | 17,15 s | 107,7 MiB |

Todas as páginas bateram em tamanho e CRC com os originais. Houve zero erros e zero respostas 429 nessa comparação. O pico de arquivos inclui imagens, temporários e CBZ prontos. O pico de memória soma os processos Java e Go em execução. O ganho é na preparação dos arquivos. A taxa de entrega depende da rede e das pausas de cada serviço.

Com quatro requisições ao mesmo servidor local, uma rodada por cenário levou 9,93 s e 8,84 s. O padrão continua em duas por servidor porque a simulação não mede a capacidade nem as regras de uma fonte externa. Aumentar esse valor exige verificar as regras da fonte e acompanhar o consumo real.

Os testes de falha injetaram 429 na fonte e no Telegram, espera de até 50 s simulados, comandos repetidos, envio lento, arquivo inválido, pouco disco e falha de gravação. O instalador passou na análise de sintaxe. A instalação limpa em Linux, o ciclo de suspensão do MUSE, a velocidade de upload e a RAM durante um envio real precisam de validação no destino.

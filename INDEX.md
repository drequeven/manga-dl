# Índice local do Telegram e recuperação

O catálogo importa o histórico de `telegram-data/state.json` para `telegram-data/library.sqlite` ao consultar a biblioteca do Telegram. A primeira leitura cria o índice. As seguintes verificam se o estado mudou antes de reimportar os dados em uma transação. O bot continua usando seu estado original para salvar entregas e progresso.

O índice inclui os capítulos confirmados do grupo atual do dono. Preserva a ordem das partes, separa os capítulos que compartilham um CBZ quando o estado registra as divisões e ignora entregas marcadas como removidas. Registros antigos sem `file_id` dependem de MTProto ou da recuperação dos identificadores pelo bot.

## Buscar obras que só estão no grupo

Com MTProto e o token do bot configurados, o catálogo verifica o grupo ao iniciar e a cada minuto. Uma consulta em andamento impede outra simultânea. Na aba **Telegram**, clique em **Sincronizar grupo** para antecipar a próxima consulta. O catálogo reutiliza a sessão do bot para consultar lotes de até 100 IDs de mensagens no grupo do estado local, até o maior marcador de leitura informado pelo Telegram. Esse marcador pode ficar atrás das mensagens mais recentes. A leitura respeita as pausas do serviço e não envia mensagens. Não é necessário fazer login com uma conta pessoal.

O catálogo guarda os títulos dos tópicos e metadados dos CBZ do próprio bot em `telegram-data/forum.json`. O arquivo parcial `forum.partial.json` guarda o progresso. Uma sincronização concluída substitui o índice anterior. O estado do bot continua intacto. O filtro estrito pode ocultar obras recuperadas sem classificação. Uma mensagem sem tópico, uma parte incompleta ou um arquivo enviado por outra conta não entra na lista. Sem os dados originais das divisões, um pacote é lido como um único CBZ com a faixa de posições no nome.

**Reindexar tudo** reinicia a consulta no primeiro ID e atualiza os registros recuperados. O histórico local continua tendo prioridade para os envios já registrados pelo bot. Se o grupo, o bot ou o dono mudar, o catálogo não mistura os índices. A pasta de dados é privada. As cópias diárias abaixo guardam apenas o estado original. É possível recriar o índice do grupo enquanto as mensagens estiverem disponíveis.

## Cópias diárias

O bot ao salvar os tópicos e o catálogo ao consultar o histórico gravam a primeira cópia do dia em `telegram-data/state-backups/state-AAAA-MM-DD.json`. São mantidas as sete datas mais recentes, pelo horário local da máquina. Se nenhum dos dois acessar o estado, não haverá cópia naquele dia.

As cópias contêm os dados privados do estado do bot, inclusive títulos, IDs e progresso, em texto simples. Mantenha o diretório privado. Para se proteger da perda da VM, salve também uma cópia em armazenamento separado e protegido. A pasta sincronizada de pedidos do PC não recebe essas cópias. Os arquivos CBZ, as credenciais, o backup do Futon e as sessões MTProto ficam fora dessas cópias.

## Recuperar

1. Pare o catálogo, o bot e o receptor. Faça uma cópia do diretório atual antes de alterar qualquer arquivo.
2. Se apenas o índice estiver corrompido, mova `library.sqlite` e seus eventuais arquivos auxiliares `-wal`, `-shm` e `-journal` para outra pasta. Mantenha o estado original.
3. Se perdeu o estado, escolha a cópia íntegra mais recente do mesmo dono e grupo e copie-a para `telegram-data/state.json`. Confira o dono configurado e use o mesmo bot. Uma cópia anterior pode conter pedidos pendentes ou deixar de fora entregas já feitas. Confira as mensagens no Telegram antes de reativar o bot para evitar reenvios.
4. Abra a biblioteca no catálogo para reconstruir o índice. Verifique títulos e capítulos antes de retomar a fila. Mensagens apagadas do Telegram não são recuperadas pelas cópias de metadados.

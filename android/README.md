# Manga DL para Android

Versão experimental para Android 8 ou superior. O aparelho conversa diretamente com o Telegram pela TDLib. O PC e a VM podem ficar desligados durante a leitura de capítulos já publicados.

## Primeiro acesso

1. Transfira apenas o arquivo `build/phone/MangaDL.apk` para o aparelho e instale-o. Essa compilação tem assinatura local de teste.
2. Abra o Manga DL e insira o `api_id` e o `api_hash` da sua aplicação em [my.telegram.org/apps](https://my.telegram.org/apps). Quem já configurou o catálogo pode consultar os próprios valores de `MANGA_DL_API_ID` e `MANGA_DL_API_HASH` no PC. Cada leitor deve usar os próprios dados.
3. Entre com telefone em formato internacional, código do Telegram e senha de duas etapas, se habilitada. É uma nova sessão da sua conta. O cliente tem as permissões dessa conta. Nunca encaminhe códigos ou credenciais a terceiros.
4. Escolha o grupo e pesquise pelo nome da obra na grade de tópicos. Se o Telegram não listar os tópicos, o app tenta reconstruí-los pelo histórico. Arquivos sem identificação de tópico ficam em **Sem tópico**.
5. Abra o capítulo. Toque na imagem para avançar ou use os botões. Ao voltar à lista, **Continuar** retoma a página salva no aparelho.

## Atualizar sem perder o acesso

A partir da versão 0.5.0, o leitor consulta a última Release pública do GitHub ao abrir a biblioteca, no máximo uma vez por dia. Em **Ajustes**, use **Verificar atualizações** a qualquer momento ou desative a consulta diária. A consulta não envia credenciais do Telegram. O download exige confirmação. O Android pode pedir autorização para instalar aplicativos desta fonte e sempre apresenta a confirmação da instalação.

Para disponibilizar outra versão, publique uma Release estável em `drequeven/manga-dl` com tag como `v0.5.1` e anexe o arquivo `MangaDL.apk` com esse nome exato. Aumente `versionCode` e `versionName` e mantenha o pacote e o certificado do app instalado. O app rejeita APKs com pacote ou assinatura diferente e códigos de versão iguais ou inferiores. Um push de código sozinho não disponibiliza atualizações.

Instale o novo APK sobre a versão anterior e escolha **Atualizar**. Mantenha o app instalado e os dados do Android intactos. O leitor reutiliza o ID e o hash salvos, a sessão da TDLib, o índice e os favoritos. Se o Telegram revogar a sessão, será necessário autenticar novamente. Desinstalar, limpar os dados do app ou escolher **Sair e limpar acesso** remove os dados locais.

## Biblioteca e configurações

- **Grupos** abre as obras. O SQLite guarda os nomes, mensagens, partes e pontos de retomada no aparelho. O índice é preenchido conforme você abre os grupos e tópicos. A sincronização busca novos envios ao abrir, sem serviço permanente em segundo plano. Se uma consulta parar, o app retoma o último lote salvo.
- **Offline** mostra os capítulos marcados com **☆ Salvar offline** no leitor. Eles continuam disponíveis após reiniciar o app, enquanto a sessão existir. Toque na estrela novamente para retirar a proteção. O arquivo passa a ser temporário.
- **Ajustes** mostra o espaço usado e permite mudar o limite dos capítulos temporários de 64 MiB a 8 GiB (padrão de 512 MiB). A limpeza elimina primeiro os menos recentemente usados e protege o capítulo aberto e os favoritos. A expiração padrão é de 30 dias desde o último acesso. Ela pode ser desativada. A verificação acontece ao abrir a biblioteca, baixar arquivos e mudar os limites.
- O limite não inclui favoritos, índice, miniaturas, banco da TDLib nem arquivos em transferência. Ao juntar partes, pode ser necessário espaço adicional equivalente ao capítulo. A opção **Limpar temporários** também solicita à TDLib que remova seus documentos em cache.
- O pré-carregamento é opcional e vem restrito ao Wi-Fi. Você pode selecionar 1, 2, 3, 4, 5, 6, 8 ou 10 capítulos. Downloads iniciados manualmente também funcionam na rede móvel.
- Desative **Sincronizar ao abrir** para consultar listas já indexadas. **Atualizar** busca os novos envios do tópico. A sincronização incremental não revisita mensagens antigas editadas ou apagadas. Para reconciliar o histórico use **Recriar índice**. A reconstrução ocorre conforme os tópicos forem abertos e mantém favoritos e progresso.

## Dados e limites

- O app mostra os primeiros resultados enquanto consulta o restante do histórico. A pesquisa considera apenas o que já chegou. Cada tópico tem sua lista, seu progresso e sua fila de pré-carregamento.
- O leitor procura fotos com a legenda `#MangaDLCapa` no grupo e baixa miniaturas de tópicos visíveis. A busca pode usar dados móveis e pode ser desligada em Ajustes. Se a capa estiver ausente, o app usa a primeira página local ou as iniciais da obra. O cache de miniaturas ocupa até 12 MiB, separado dos downloads.
- O histórico da antiga lista geral não é atribuído automaticamente às obras, pois os nomes dos arquivos podem se repetir entre tópicos.
- A participação no grupo e o histórico visível à conta determinam o que aparece. A listagem inclui arquivos de qualquer participante. Confira a procedência dos arquivos antes de abrir.
- O app baixa o CBZ completo antes da leitura. Arquivos divididos precisam do padrão `.cbz.part01` e da legenda `Parte 1/3 de ...` usada pelo bot.
- A sessão, o índice e os capítulos ficam no armazenamento privado do app, sem criptografia adicional do aplicativo. **Sair e limpar acesso** encerra a sessão e remove as cópias locais, inclusive os favoritos e o progresso.
- No modo **Webtoon**, role verticalmente e toque na imagem para esconder ou exibir os controles. O botão no fim do capítulo passa ao próximo. **Página única** alterna o modo e mantém a página atual. A preferência também fica em Ajustes.
- A conta precisa existir e o login depende dos métodos de confirmação disponibilizados pelo Telegram. Não há cadastro, recuperação de senha ou login via QR nesta versão.

## Compilação e teste

No Windows, com Python 3, curl e JDK 21 (JBR do Android Studio ou JAVA_HOME), execute na raiz do repositório:

```powershell
python android/build.py
```

O script obtém as ferramentas Android 36 e a biblioteca nativa do Maven Central, verifica os arquivos baixados e gera um APK com assinatura de teste em `build/phone/`. A chave de teste fica em `~/.android/manga-dl/reader-debug.keystore`, fora do repositório. A primeira compilação copia a chave anterior de `build/phone/`, se existir. Para atualizar a instalação em outro ambiente de compilação, preserve a chave original e o identificador do pacote e incremente o código de versão. Nunca publique a chave. Para distribuição de produção, use uma chave de distribuição própria.

Para testar sem conta, coloque uma cópia de um CBZ em `build/phone/fixture.cbz` e execute `python android/build.py --smoke`. O pacote separado `local.mangadl.smoke` usa respostas simuladas e divide esse CBZ em duas partes. Verifique a navegação, a retomada e os pedidos de pré-carregamento pelo marcador `ReaderFixture` do logcat. **Não distribua Smoke.apk**, pois ele contém o CBZ de teste.

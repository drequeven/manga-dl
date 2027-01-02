# Leitura de documentos do Telegram por intervalo

O catálogo pode ler trechos de um CBZ usando o ID do grupo e o da mensagem, inclusive para documentos acima do limite de download da Bot API. Os comandos e envios do bot continuam na Bot API. O auxiliar é opcional e já fica dentro do JAR. Instale o Python e o Telethon na máquina que serve o catálogo.

## Configuração

O catálogo lê `MANGA_DL_API_ID` e `MANGA_DL_API_HASH` do arquivo `.env` na pasta de trabalho, uma variável por linha no formato `NOME=valor`. Variáveis do processo têm prioridade. O catálogo procura automaticamente o Python em `telegram-data/venv` se `MANGA_DL_PYTHON` estiver ausente. Reinicie o catálogo após alterações. O arquivo é ignorado pelo Git. Mantenha o token do bot no arquivo separado usado pelo receptor.

Use Python 3.10 ou posterior. Crie um ambiente dedicado fora da pasta pública da biblioteca. No PowerShell, execute na pasta de trabalho do catálogo.

```powershell
python -m venv telegram-data/venv
$env:MANGA_DL_PYTHON = (Resolve-Path telegram-data/venv/Scripts/python.exe).Path
& $env:MANGA_DL_PYTHON -m pip install 'Telethon>=1.40,<2'
```

Em Linux ou macOS, use os comandos abaixo.

```sh
python3 -m venv telegram-data/venv
export MANGA_DL_PYTHON="$PWD/telegram-data/venv/bin/python"
"$MANGA_DL_PYTHON" -m pip install 'Telethon>=1.40,<2'
```

No ambiente privado do processo do catálogo, defina as variáveis abaixo antes de iniciar. Evite registrar segredos no histórico do terminal. Obtenha o par de credenciais do aplicativo em [my.telegram.org](https://my.telegram.org).

| Variável | Valor |
| --- | --- |
| `MANGA_DL_AUTO_SYNC` | Por padrão o catálogo sincroniza o grupo a cada minuto. Use `0` no ambiente ou no `.env` para desligar as consultas automáticas. |
| `MANGA_DL_API_ID` | ID numérico do aplicativo Telegram |
| `MANGA_DL_API_HASH` | Hash do mesmo aplicativo |
| `MANGA_DL_PYTHON` | Caminho absoluto para o interpretador do ambiente acima. Sem esta variável, usa python no Windows ou python3 em outros sistemas |
| `MANGA_DL_TRANSFER_BOTS` | Opcional. Até três tokens adicionais separados por vírgula, apenas de bots autorizados a acessar os documentos |

Mantenha também o token de leitura do catálogo conforme o README. As credenciais de aplicativo não substituem o token. O auxiliar não exige login de usuário, não consome comandos e não cria arquivos de sessão. O modo isolado do Python ignora pacotes instalados apenas com `pip --user`.

## Operação

Cada bot abre uma sessão em memória na primeira leitura. Pedidos simultâneos preferem o bot com menos trabalho pendente. Cada processo respeita a pausa indicada pelo Telegram para seu bot. O auxiliar valida grupo e mensagem e nunca reutiliza um `file_id` de outro bot. Um bot adicional só consegue colaborar se tiver acesso à mensagem original.

O indicador de configuração não testa a conexão. Abra um capítulo do grupo e verifique as páginas. Se falhar, confira o interpretador com `python -I -c "import telethon; print(telethon.__version__)"` usando o executável configurado. Confira também o acesso ao grupo e a existência das mensagens. Documentos com identificador da Bot API podem ser recuperados pelo catálogo por partes inteiras dentro do limite dessa API. Para desativar o MTProto, retire as duas variáveis de aplicativo e reinicie o catálogo.

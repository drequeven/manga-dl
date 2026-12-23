# Futon Web Catalog & Downloader (`manga-dl`)

> 🌐 **Language / Idioma:** [English](#english) | [Português (BR)](#português-br)

---

## Português (BR)

Uma interface **Web local** (e modo CLI opcional) para PC que usa a mesma biblioteca de *parsers* do aplicativo Android [**Futon**](https://github.com/AppFuton/Futon) (`kotatsu-parsers-redo`), além de suporte integrado para **Novels da WNTL**.

Ideal para quem quer **buscar em várias fontes de uma vez**, **importar o backup do Futon**, **ler direto no navegador** ou **baixar mangás (`.cbz`) e light novels (`.epub`) no PC** sem travar o celular.

### ✨ Principais recursos
- **Importação de Backup do Futon (`.zip`):** importe seu backup local do Futon (favoritos, categorias e histórico) para achar seus mangás instantaneamente.
- **Catálogo com +1.300 fontes:** filtre por idioma (`pt`, `en`, `es`, etc.) ou pesquise um título em **todas as fontes filtradas de uma só vez** em tempo real.
- **Seleção em lote:** marque vários mangás no catálogo ou no backup e coloque todos os capítulos na fila de download.
- **Compactação inteligente de imagens (`.cbz`):** reduza mangás pesados (1 GB+) convertendo PNGs/JPGs grandes para JPEG otimizado e redimensionando a largura máxima (*Compactado: 82% / 1600px* ou *Máxima economia: 70% / 1200px*), preservando WebP/AVIF quando menor.
- **Retomada inteligente e persistência:**
  - Salva a fila em `downloads/downloads-jobs.json` e o progresso página por página em `.cache/`.
  - Se fechar o programa ou cair a conexão, clique em **Tentar Novamente / Retomar Falhas** para baixar apenas o que faltou.
- **Leitor Web embutido (Mangás e Novels):**
  - Prioriza automaticamente capítulos **já baixados localmente** (`LOCAL (CBZ)` / `LOCAL`), funcionando até offline.
  - Modo **Webtoon (rolagem)** ou **Página Única** (`←` / `→` / `A` / `D` / `ESC`).
- **Novels (WNTL → EPUB):** navegue no catálogo da `wntl.net`, leia capítulos na web (temas Escuro, Sépia e Claro) ou baixe capítulos selecionados empacotados em **`.epub`** pronto para o Futon.
- **Aba Baixados & Logs:** visualize tudo o que já foi baixado em disco e acompanhe erros detalhados na aba **Logs** (`logs/manga-dl.log`).

### 📋 Pré-requisitos
- **Java JDK 17 ou superior** instalado e no `PATH` (testado com JDK 26).
  - Não precisa instalar Gradle manualmente — o projeto já inclui o `gradlew.bat` / `gradlew`.

### 🚀 Como usar no PC

#### Windows (jeito mais rápido)
1. Clone ou baixe este repositório:
   ```powershell
   git clone https://github.com/drequeven/manga-dl.git
   cd manga-dl
   ```
2. Compile o pacote executável (só precisa na primeira vez ou após atualizar):
   ```powershell
   .\gradlew.bat installDist
   ```
3. Dê dois cliques em **`iniciar-catalogo.bat`** (ou execute `.\iniciar-catalogo.bat` no terminal).
4. O navegador abrirá automaticamente em `http://127.0.0.1:8080` *(se a porta `8080` já estiver em uso, ele escolhe a próxima porta livre, como `8081`, e exibe no terminal)*.

#### Linux / macOS
```bash
git clone https://github.com/drequeven/manga-dl.git
cd manga-dl
./gradlew run --console=plain
```

#### Modo Terminal (CLI)
Se preferir usar apenas no terminal sem interface web:
```powershell
.\build\install\manga-dl\bin\manga-dl.bat --cli
```

### 📱 Como importar seu backup do Futon e levar os arquivos para o celular
1. No aplicativo **Futon** (Android): vá em **Configurações → Backup e restauração → Criar backup** para gerar um arquivo `.zip`.
2. Envie esse `.zip` para o PC e arraste-o para a aba **Meu Backup** na interface web.
3. Baixe os mangás em **`.cbz`** ou novels em **`.epub`** (eles ficam salvos dentro da pasta `downloads/`).
4. Copie os arquivos `.cbz` / `.epub` para o celular e abra normalmente no Futon.

---

## English

A local **Web UI** (and optional CLI) for desktop that uses the same parser library as the [**Futon**](https://github.com/AppFuton/Futon) Android app (`kotatsu-parsers-redo`), plus built-in support for **WNTL Web Novels**.

Designed for **searching across all sources at once**, **importing your Futon backup**, **reading directly in the browser**, or **downloading manga (`.cbz`) and light novels (`.epub`) on your PC** without lagging your phone.

### ✨ Key Features
- **Futon Backup Import (`.zip`):** import your local Futon backup (favorites, categories, and history) to find your titles instantly.
- **1,300+ Manga Sources:** filter by language (`pt`, `en`, `es`, etc.) or search a title across **all filtered sources simultaneously** in real time.
- **Batch Selection:** select multiple manga directly from the grid and queue all their chapters at once.
- **Smart Image Compression (`.cbz`):** shrink huge manga (1 GB+) by converting heavy PNG/JPG pages into optimized JPEG with max-width resizing (*Balanced: 82% / 1600px* or *High: 70% / 1200px*), keeping WebP/AVIF intact when already smaller.
- **Resumable Downloads & Persistence:**
  - Persists download queue in `downloads/downloads-jobs.json` and per-page progress in `.cache/`.
  - If a download fails or you close the app, click **Retry / Resume** to download only missing chapters and pages.
- **Built-in Web Reader (Manga & Novels):**
  - Automatically prioritizes **already-downloaded local files** (`LOCAL (CBZ)` / `LOCAL`), working even offline.
  - Supports **Webtoon (vertical scroll)** and **Single Page** modes (`←` / `→` / `A` / `D` / `ESC`).
- **Novels (WNTL → EPUB):** browse the `wntl.net` catalog, read chapters in the browser (Dark, Sepia, Light themes), or export selected chapters as **`.epub`** for Futon.
- **Downloaded Library & Diagnostics:** browse all downloaded `.cbz`/`.epub` files in the **Baixados** tab and inspect detailed errors in the **Logs** tab (`logs/manga-dl.log`).

### 📋 Prerequisites
- **Java JDK 17+** installed and available in `PATH`.
- No manual Gradle installation required (Gradle wrapper is included).

### 🚀 Quick Start

#### Windows
```powershell
git clone https://github.com/drequeven/manga-dl.git
cd manga-dl
.\gradlew.bat installDist
.\iniciar-catalogo.bat
```
Your browser will open automatically at `http://127.0.0.1:8080` (or the next free port if `8080` is busy).

#### Linux / macOS
```bash
git clone https://github.com/drequeven/manga-dl.git
cd manga-dl
./gradlew run --console=plain
```

#### CLI Mode
```powershell
.\build\install\manga-dl\bin\manga-dl.bat --cli
```

---

### 🙏 Credits & License
- Built on top of [`kotatsu-parsers-redo`](https://github.com/Kotatsu-Redo/kotatsu-parsers-redo) and inspired by [`AppFuton/Futon`](https://github.com/AppFuton/Futon).
- Novel support powered by `wntl.net` public endpoints.
- Licensed under **GPL-3.0** (matching upstream parser library).

package local.mangadl

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.awt.Desktop
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

fun parseChapterSelection(input: String, total: Int): List<Int> {
    val trimmed = input.trim().lowercase()
    if (trimmed == "all" || trimmed == "todos" || trimmed.isEmpty()) {
        return (0 until total).toList()
    }
    val indices = linkedSetOf<Int>()
    for (part in trimmed.split(",")) {
        val p = part.trim()
        if (p.contains("-")) {
            val bounds = p.split("-")
            if (bounds.size == 2) {
                val start = bounds[0].trim().toIntOrNull()
                val end = bounds[1].trim().toIntOrNull()
                if (start != null && end != null) {
                    val a = (start - 1).coerceIn(0, total - 1)
                    val b = (end - 1).coerceIn(0, total - 1)
                    for (i in minOf(a, b)..maxOf(a, b)) indices.add(i)
                }
            }
        } else {
            val idx = p.toIntOrNull()
            if (idx != null && idx in 1..total) {
                indices.add(idx - 1)
            }
        }
    }
    return indices.toList()
}

private fun lockBotState() {
    val file = File("telegram-data").apply { mkdirs() }.resolve("bot.lock")
    val channel = java.io.RandomAccessFile(file, "rw").channel
    val lock = checkNotNull(channel.tryLock()) { "Outro processo já está usando os registros do bot." }
    Runtime.getRuntime().addShutdownHook(Thread { lock.release(); channel.close() })
}

fun main(args: Array<String>) {
    if (args.contains("--indexar-telegram")) {
        val confirm = args.contains("--confirmar")
        if (confirm) lockBotState()
        val context = CliMangaLoaderContext()
        val bot = TelegramBot(context, DownloadManager(context), if (confirm) telegramToken() else "offline")
        val count = bot.indexSaved(confirm)
        println(if (confirm) "Novos identificadores salvos: $count" else "Simulação local · identificadores faltando: $count")
        return
    }
    if (args.contains("--receber-pc")) {
        runPcReceiver(args.contains("--uma-vez"))
        return
    }
    if (args.contains("--cli")) {
        runCli()
        return
    }

    val context = CliMangaLoaderContext()
    if ("--mobile" in args) {
        telegramToken()
        WebServer(context).startMobile()
        println("Leitor móvel em http://127.0.0.1:8787/ · usuário leitor")
        println("Senha em telegram-data/mobile-password.txt · use HTTPS para acessar de outro dispositivo.")
        println("Pressione Ctrl+C para encerrar.")
        Thread.currentThread().join()
        return
    }
    val downloadManager = DownloadManager(context)
    AppLogger.info("PAGES", PageEngine.status())
    val telegramToken = System.getenv("TELEGRAM_BOT_TOKEN")?.trim().orEmpty()
    check(!args.contains("--telegram") || telegramToken.isNotEmpty()) { "TELEGRAM_BOT_TOKEN não definido." }
    if (telegramToken.isNotEmpty()) {
        lockBotState()
        val bot = TelegramBot(context, downloadManager, telegramToken)
        bot.start()
        Runtime.getRuntime().addShutdownHook(Thread { bot.stop() })
        println(" Bot do Telegram ativo (long polling).")
    }

    val webServer = WebServer(context, downloadManager)
    webServer.start(8080)
    val url = "http://127.0.0.1:${webServer.port}"
    println("==================================================")
    println(" Futon Web Catalog rodando em: $url")
    println(" Pasta de downloads: ${downloadManager.rootDownloadsDir.absolutePath}")
    println(" Pressione Ctrl+C para encerrar.")
    println("==================================================")

    try {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(URI(url))
        }
    } catch (_: Exception) {
        // Ignore if headless
    }

    Thread.currentThread().join()
}

private fun runCli() = runBlocking {
    val context = CliMangaLoaderContext()
    val allSources = context.parsers.sources.filter { !it.isBroken && it.contentType.name != "HENTAI" &&
        !isAdult(org.json.JSONObject().put("title", it.title).put("source", it.name)) }

    println("=== Futon / Kotatsu Manga Downloader CLI ===")
    print("Filtrar fontes por idioma (ex: pt, en, es, ou Enter para todos): ")
    val langFilter = readlnOrNull()?.trim()?.lowercase().orEmpty()

    val filteredByLang = if (langFilter.isEmpty()) {
        allSources
    } else {
        allSources.filter { it.locale.lowercase().startsWith(langFilter) }
    }

    print("Filtrar fontes por nome (ou Enter para listar todas as ${filteredByLang.size}): ")
    val nameFilter = readlnOrNull()?.trim()?.lowercase().orEmpty()
    val matchingSources = if (nameFilter.isEmpty()) {
        filteredByLang
    } else {
        filteredByLang.filter { it.title.lowercase().contains(nameFilter) || it.name.lowercase().contains(nameFilter) }
    }

    if (matchingSources.isEmpty()) {
        println("Nenhuma fonte encontrada com esses filtros.")
        return@runBlocking
    }

    val displaySources = matchingSources.take(50)
    displaySources.forEachIndexed { idx, src ->
        println("${idx + 1}. ${src.title} [${src.locale}]")
    }
    if (matchingSources.size > 50) {
        println("... mostrando 50 de ${matchingSources.size}. Refine o filtro de nome se precisar.")
    }

    print("\nEscolha o numero da fonte: ")
    val srcIndex = readlnOrNull()?.trim()?.toIntOrNull()?.minus(1)
    if (srcIndex == null || srcIndex !in displaySources.indices) {
        println("Selecao invalida.")
        return@runBlocking
    }

    val source = displaySources[srcIndex]
    val parser = context.newParserInstance(source)
    println("Fonte selecionada: ${source.title}")

    print("Digite o nome do manga para buscar no catalogo: ")
    val query = readlnOrNull()?.trim().orEmpty()
    if (query.isEmpty()) {
        println("Busca vazia.")
        return@runBlocking
    }

    println("Buscando '$query' em ${source.title}...")
    val results: List<Manga> = try {
        parser.getList(
            offset = 0,
            order = SortOrder.POPULARITY,
            filter = MangaListFilter(query = query),
        ).filterNot { isAdult(it.record()) }
    } catch (e: Exception) {
        println("Erro ao buscar na fonte: ${e.message}")
        return@runBlocking
    }

    if (results.isEmpty()) {
        println("Nenhum manga encontrado para '$query'.")
        return@runBlocking
    }

    results.take(20).forEachIndexed { idx, manga ->
        println("${idx + 1}. ${manga.title}")
    }

    print("\nEscolha o numero do manga: ")
    val mangaIndex = readlnOrNull()?.trim()?.toIntOrNull()?.minus(1)
    if (mangaIndex == null || mangaIndex !in results.take(20).indices) {
        println("Selecao invalida.")
        return@runBlocking
    }

    val selectedManga = results[mangaIndex]
    println("Carregando detalhes e capitulos de '${selectedManga.title}'...")
    val details = try {
        parser.getDetails(selectedManga)
    } catch (e: Exception) {
        println("Erro ao carregar detalhes: ${e.message}")
        return@runBlocking
    }

    if (isAdult(details.record())) return@runBlocking println("Obra oculta pelo filtro de conteúdo")
    val chapters: List<MangaChapter> = details.chapters.orEmpty()
    if (chapters.isEmpty()) {
        println("Nenhum capitulo encontrado.")
        return@runBlocking
    }

    println("\nCapitulos disponiveis (${chapters.size}):")
    chapters.forEachIndexed { idx, ch ->
        val title = ch.title?.takeIf { it.isNotBlank() } ?: "Capitulo ${ch.number}"
        println("${idx + 1}. $title")
    }

    print("\nQuais capitulos baixar? (ex: all, 1-5, 1,3,5): ")
    val chInput = readlnOrNull().orEmpty()
    val selectedIndices = parseChapterSelection(chInput, chapters.size)
    if (selectedIndices.isEmpty()) {
        println("Nenhum capitulo selecionado.")
        return@runBlocking
    }

    val outDir = bookDirectory(File("downloads"), details.record()).apply { mkdirs() }
    File(outDir, "metadata.json").writeSafely(details.record().toString(2))
    println("Salvando em: ${outDir.absolutePath}\n")

    for (idx in selectedIndices) {
        val chapter = chapters[idx]
        val chName = sanitizeFileName(chapter.title?.takeIf { it.isNotBlank() } ?: "Cap_${chapter.number}")
        val cbzFile = File(outDir, "${String.format("%04d", idx + 1)}_$chName.cbz")
        println("Baixando [${idx + 1}/${chapters.size}] $chName...")

        val pages = try {
            parser.getPages(chapter)
        } catch (e: Exception) {
            println("  Erro ao listar paginas: ${e.message}")
            continue
        }

        if (pages.isEmpty()) {
            println("  Nenhuma pagina encontrada.")
            continue
        }

        val temp = File.createTempFile(".cli-", ".tmp", outDir)
        var saved = 0
        ZipOutputStream(FileOutputStream(temp)).use { zip ->
            pages.forEachIndexed { pageIdx, page ->
                val imageUrl = try {
                    parser.getPageUrl(page)
                } catch (e: Exception) {
                    println("  Erro ao obter URL da pagina ${pageIdx + 1}: ${e.message}")
                    return@forEachIndexed
                }

                val req = Request.Builder()
                    .url(imageUrl)
                    .header("Referer", details.publicUrl)
                    .build()

                try {
                    context.httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            println("  Falha HTTP ${resp.code} na pagina ${pageIdx + 1}")
                            return@use
                        }
                        val bytes = resp.body.bytes()
                        val contentType = resp.header("Content-Type").orEmpty()
                        val ext = when {
                            contentType.contains("png") -> "png"
                            contentType.contains("webp") -> "webp"
                            else -> "jpg"
                        }
                        val entryName = "${String.format("%03d", pageIdx + 1)}.$ext"
                        zip.putNextEntry(ZipEntry(entryName))
                        zip.write(bytes)
                        zip.closeEntry()
                        saved++
                    }
                } catch (e: Exception) {
                    println("  Erro ao baixar pagina ${pageIdx + 1}: ${e.message}")
                }
            }
        }
        if (saved != pages.size) {
            temp.delete()
            println("  Download incompleto. CBZ anterior preservado.")
            continue
        }
        temp.publishTo(cbzFile)
        println("  Salvo: ${cbzFile.name} (${pages.size} paginas)")
    }

    println("\nConcluido!")
}

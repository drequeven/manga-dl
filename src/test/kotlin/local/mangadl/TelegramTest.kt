package local.mangadl

import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class TelegramTest {
    @get:Rule val folder = TemporaryFolder()

    private fun obra(title: String, source: String, alts: List<String> = emptyList(), authors: String = "") =
        JSONObject().put("id", "1").put("source", source).put("title", title).put("authors", authors)
            .put("altTitles", org.json.JSONArray(alts)).put("url", "https://exemplo/$source/1")

    @Test fun juntaVersoesDaMesmaObra() {
        val coreano = obra("Solo Leveling", "A", alts = listOf("Na Honjaman Level Up"))
        val pt = obra("Solo Leveling", "B", alts = listOf("Somente Eu Subo de Nível"))
        check(TitleIndex.sameWork(TitleIndex.entryOf(coreano), TitleIndex.entryOf(pt)))

        // Nome alternativo em comum liga os dois.
        val a = obra("Nome Estranho", "A", alts = listOf("Título Real"))
        val b = obra("Outro Nome", "B", alts = listOf("Título Real"))
        check(TitleIndex.sameWork(TitleIndex.entryOf(a), TitleIndex.entryOf(b)))

        // Obras diferentes com autor diferente não se misturam.
        val x = obra("Mesmo Nome", "A", authors = "Autor Um")
        val y = obra("Mesmo Nome", "B", authors = "Autor Dois")
        check(!TitleIndex.sameWork(TitleIndex.entryOf(x), TitleIndex.entryOf(y)))

        // Títulos parecidos com sobreposição forte de palavras.
        val c = obra("O Retorno do Rei Demônio", "A")
        val d = obra("O Retorno do Rei Demônio", "B")
        check(TitleIndex.sameWork(TitleIndex.entryOf(c), TitleIndex.entryOf(d)))
        check(!TitleIndex.sameWork(TitleIndex.entryOf(obra("O Retorno do Rei", "A")), TitleIndex.entryOf(obra("A Volta da Rainha", "B"))))
    }

    @Test fun hashDoZipMudaSemPerderLeitura() {
        val f = File(folder.root, "cap.cbz")
        ZipOutputStream(f.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("001.jpg")); zip.write(ByteArray(2048) { 7 }); zip.closeEntry()
        }
        val antes = f.readBytes().fold(0L) { h, b -> h * 31 + b }
        val tamanho = f.length()
        ZipHash.scramble(f)
        check(f.length() > tamanho)
        val depois = f.readBytes().fold(0L) { h, b -> h * 31 + b }
        check(antes != depois)
        ZipFile(f).use { z -> check(z.getEntry("001.jpg") != null); check(z.getInputStream(z.getEntry("001.jpg")).readAllBytes().size == 2048) }
        // Chamar de novo ainda é válido e muda outra vez.
        ZipHash.scramble(f)
        check(f.length() > tamanho)
        ZipFile(f).use { z -> check(z.getEntry("001.jpg") != null) }
    }
}

package ai.videosearch.pipeline

import ai.videosearch.media.VideoDownloader
import ai.videosearch.media.VideoScanner
import ai.videosearch.storage.MediaStorage
import io.quarkus.narayana.jta.QuarkusTransaction
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Fonte em resolução máxima para recortar as áreas escolhidas (pelo usuário no modo manual ou pela IA no automático).
 * O player e a varredura usam a cópia leve (até 720p); para links de redes sociais, logo depois do download leve,
 * a maior resolução disponível é baixada em segundo plano e o recorte é feito nela, no mesmo instante do vídeo.
 * Upload e link direto já são o arquivo original. Se a cópia em alta não chegar a tempo, o recorte usa a cópia leve.
 */
@ApplicationScoped
class HiResVideos {
    private val log = Logger.getLogger(HiResVideos::class.java)
    private val pool = Executors.newVirtualThreadPerTaskExecutor()
    private val running = ConcurrentHashMap<UUID, CompletableFuture<Path?>>()
    private val failed = ConcurrentHashMap.newKeySet<UUID>()

    @Inject lateinit var storage: MediaStorage
    @Inject lateinit var downloader: VideoDownloader
    @Inject lateinit var scanner: VideoScanner

    /** Quanto tempo o recorte espera a cópia em alta que ainda está baixando. */
    @ConfigProperty(name = "vps.hires.wait", defaultValue = "180s")
    lateinit var wait: Duration

    /** Começa a baixar a cópia em alta em segundo plano, sem segurar a busca. */
    fun prefetch(searchId: UUID) {
        start(searchId)
    }

    /** O melhor arquivo disponível agora para recortar; espera a cópia em alta se ela já estiver a caminho. */
    fun source(searchId: UUID): Path {
        val s = QuarkusTransaction.requiringNew().call { Search.findById(searchId) } ?: throw NoSuchElementException("busca não encontrada")
        val primary = storage.path(s.videoKey!!)
        s.hqVideoKey?.takeIf(storage::exists)?.let { return storage.path(it) }
        if (s.sourceType != SourceType.URL || searchId in failed) return primary
        return runCatching { start(searchId).get(wait.toMillis(), TimeUnit.MILLISECONDS) }
            .onFailure { log.warnf("cópia em alta da busca %s não ficou pronta: %s", searchId, it.message) }
            .getOrNull() ?: primary
    }

    private fun start(searchId: UUID): CompletableFuture<Path?> = running.computeIfAbsent(searchId) {
        CompletableFuture.supplyAsync({ fetch(searchId) }, pool).whenComplete { _, _ -> running.remove(searchId) }
    }

    private fun fetch(searchId: UUID): Path? {
        val s = QuarkusTransaction.requiringNew().call { Search.findById(searchId) } ?: return null
        s.hqVideoKey?.takeIf(storage::exists)?.let { return storage.path(it) }
        val url = s.sourceUrl?.takeIf { s.sourceType == SourceType.URL } ?: return null
        val primary = storage.path(s.videoKey ?: return null)
        val file = try {
            downloader.downloadBest(url) ?: return null
        } catch (e: Exception) {
            log.warnf("não baixou a cópia em alta da busca %s: %s", searchId, e.message)
            failed += searchId
            return null
        }
        try {
            val hq = scanner.dimensions(file)
            val low = scanner.dimensions(primary)
            // sem ganho de resolução, o recorte segue na cópia que já existe
            val key = if (hq != null && (low == null || hq.first.toLong() * hq.second > low.first.toLong() * low.second)) {
                val ext = file.fileName.toString().substringAfterLast('.', "mp4").lowercase().takeIf { it in SearchPipeline.VIDEO_EXT } ?: "mp4"
                "${SearchPipeline.base(searchId)}/video_hq.$ext".also { storage.putFile(it, file) }
            } else {
                s.videoKey!!
            }
            QuarkusTransaction.requiringNew().run { Search.findById(searchId)?.hqVideoKey = key }
            log.infof("busca %s: recortes em %s (leve %s)", searchId, hq?.let { "${it.first}x${it.second}" }, low?.let { "${it.first}x${it.second}" })
            return storage.path(key)
        } finally {
            runCatching { Files.deleteIfExists(file); file.parent?.toFile()?.takeIf { it.name.startsWith("vps-dl") }?.deleteRecursively() }
        }
    }
}

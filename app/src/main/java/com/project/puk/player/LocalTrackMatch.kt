package com.project.puk.player

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln

/** Metadata matching, not acoustic identification. Version/duration gates precede ranking. */
internal object LocalTrackMatch {
    data class Candidate(val id: String, val title: String, val channel: String, val duration: Double,
        val verified: Boolean = false, val viewCount: Long = 0, val artists: List<String> = emptyList())
    enum class Reason { INVALID_ID, DURATION, VERSION, TITLE, ARTIST, ACCEPTED }
    private val cyrillic = mapOf(
        'а' to "a",'б' to "b",'в' to "v",'г' to "g",'д' to "d",'е' to "e",'ё' to "e",'ж' to "zh",'з' to "z",
        'и' to "i",'й' to "y",'к' to "k",'л' to "l",'м' to "m",'н' to "n",'о' to "o",'п' to "p",'р' to "r",
        'с' to "s",'т' to "t",'у' to "u",'ф' to "f",'х' to "kh",'ц' to "ts",'ч' to "ch",'ш' to "sh",'щ' to "shch",
        'ъ' to "",'ы' to "y",'ь' to "",'э' to "e",'ю' to "yu",'я' to "ya",'і' to "i",'ї' to "yi",'є' to "ye",'ґ' to "g")
    internal fun normalize(value: String): String {
        val romanized = value.lowercase(Locale.ROOT).map { cyrillic[it] ?: it.toString() }.joinToString("")
        return Normalizer.normalize(romanized,Normalizer.Form.NFKD).replace(Regex("\\p{M}"),"")
            .replace(Regex("[^\\p{L}\\p{N}]+")," ").trim().replace(Regex("\\s+")," ")
    }
    // Explicit, verified spelling/channel equivalents. Never apply fuzzy artist matching.
    private val artistAliases = listOf(
        listOf("Animal Jazz", "Animal ДжаZ", "animaljazzband"),
        listOf("Max Korzh", "Макс Корж", "Maks Korzh"),
        listOf("4К", "4K", "4'K"),
        listOf("Гражданская оборона", "Grazhdanskaya Oborona", "Grahzdanskaya Oborona")
    )
    private fun artistNames(value: String): Set<String> {
        val name = normalize(value)
        return artistAliases.firstOrNull { group -> group.any { normalize(it) == name } }
            ?.map(::normalize)?.toSet() ?: setOf(name)
    }
    private fun channelName(value: String) = normalize(value).removeSuffix(" topic").removeSuffix("vevo").trim()
    private val feature = Regex("\\([^)]*\\b(?:feat\\.?|featuring|ft\\.?)\\b[^)]*\\)|\\b(?:feat\\.?|featuring|ft\\.?)\\s+[^()\\[\\]–—-]+",RegexOption.IGNORE_CASE)
    private val context = Regex("\\([^)]*\\b(?:from|original (?:series |motion picture )?soundtrack)\\b[^)]*\\)",RegexOption.IGNORE_CASE)
    private val decoration = Regex("\\b(?:official\\s+(?:(?:music|lyric|lyrics)\\s+)?(?:audio|video|visuali[sz]er)|lyric(?:s|\\s+video)?|music\\s+video|visuali[sz]er|hd|4k)\\b",RegexOption.IGNORE_CASE)
    private val modes = Regex("\\b(?:ultra slowed|super slowed|slowed|sped up|speed up|nightcore|remix|remaster(?:ed)?|reverb|live|acoustic|instrumental|cover|karaoke|extended|radio edit|8d|bass boosted|bassboosted)\\b")
    private val productionCredit = Regex("""\s*[\[(]\s*(?:prod\.?|produced)\s+by\s+[^()\[\]]{1,100}[\])]\s*$""", RegexOption.IGNORE_CASE)
    private fun stripProductionCredit(value: String): String {
        val suffix = productionCredit.find(value) ?: return value
        // Preserve recording/version qualifiers even when placed inside a production credit.
        if (modes.containsMatchIn(normalize(suffix.value))) return value
        return value.removeRange(suffix.range).trim()
    }
    private fun searchTitle(value: String) = stripProductionCredit(value.replace(feature,"").replace(context,"")).trim()
    internal fun queries(name: String, artists: List<String>): List<String> {
        val clean = searchTitle(name)
        val main = artists.firstOrNull().orEmpty()
        val credits = artists.filter { normalize(it) !in normalize(clean) }.joinToString(" ")
        val alternate = artistAliases.firstOrNull { group -> group.any { normalize(it) == normalize(main) } }
            ?.firstOrNull { normalize(it) != normalize(main) }.orEmpty()
        return listOf("$main $clean", "${alternate.ifBlank { credits }} $clean", "$main $clean topic",
            "${normalize(main)} ${normalize(clean)}")
            .map { it.trim().replace(Regex("\\s+")," ").take(300) }.filter(String::isNotBlank)
            .distinctBy { it.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+")," ").trim() }.take(4)
    }
    private fun clean(value: String): String = normalize(searchTitle(value)
        .replace(Regex("[\\(\\[]\\s*(?:audio|hd|4k)\\s*[\\)\\]]",RegexOption.IGNORE_CASE),"")
        .replace(decoration,""))
        .replace(Regex("\\bremastered\\b"),"remaster").replace(Regex("\\b(\\d{4}) remaster\\b"),"remaster $1")
    private fun version(value: String) = modes.findAll(value).map { it.value }.toSet()
    private fun canonical(value: String): String {
        val modifiers = modes.findAll(value).map { it.value }.toList()
        return (value.replace(modes," ").trim().replace(Regex("\\s+")," ")+" "+modifiers.sorted().joinToString(" ")).trim()
    }
    private fun titleVariants(value: String, artists: List<String>): Set<String> {
        val variants = linkedSetOf(clean(value))
        // Credits occur at either end (e.g. "interruptor (Slowed) - zero pill").
        repeat(artists.size + 1) {
            for (text in variants.toList()) for (artist in artists.flatMap { artistNames(it) }.filter(String::isNotBlank)) {
                if (text.startsWith("$artist ")) variants += text.removePrefix(artist).trim().removePrefix("and ").removePrefix("x ")
                if (text.endsWith(" $artist")) variants += text.removeSuffix(artist).trim().removeSuffix(" and").removeSuffix(" x")
            }
        }
        return variants.filter(String::isNotBlank).map(::canonical).toSet()
    }
    private fun phrase(haystack: String, needle: String) = needle.isNotBlank() && " $needle " in " $haystack "
    private fun titleScore(expected: String, actual: Set<String>, allowSpelling: Boolean): Double {
        if (expected in actual) return 100.0
        if (!allowSpelling) return 0.0
        if (version(expected).any { it in setOf("remix","remaster") }) return 0.0
        // A small spelling/transliteration discrepancy in an otherwise complete title.
        return actual.filter { it.length >= 12 && expected.length >= 12 && it.split(' ').size == expected.split(' ').size }
            .filter { version(it) == version(expected) }
            .filter { Regex("\\d+").findAll(it).map { m->m.value }.toList() == Regex("\\d+").findAll(expected).map { m->m.value }.toList() }
            .map { text ->
                val distance = distance(expected,text)
                if (distance <= (if (maxOf(expected.length,text.length)>=24) 2 else 1)) 94.0-distance else 0.0
            }.maxOrNull() ?: 0.0
    }
    private fun distance(a: String,b: String): Int {
        if (abs(a.length-b.length)>2) return 3
        var previous=IntArray(b.length+1) {it}
        for(i in a.indices) {
            val row=IntArray(b.length+1);row[0]=i+1
            for(j in b.indices) row[j+1]=minOf(row[j]+1,previous[j+1]+1,previous[j]+if(a[i]==b[j]) 0 else 1)
            previous=row
        }
        return previous[b.length]
    }
    private data class Match(val candidate: Candidate,val score: Double,val artistChannel: Boolean,val signature: Set<String>)
    private fun match(name: String,artists: List<String>,durationMs: Long,c: Candidate): Pair<Reason,Match?> {
        if (!c.id.matches(Regex("[A-Za-z0-9_-]{11}"))) return Reason.INVALID_ID to null
        if (durationMs<=0 || !c.duration.isFinite() || c.duration <= 0 || abs(c.duration*1000-durationMs)>maxOf(5000,durationMs/50)) return Reason.DURATION to null
        val expected=canonical(clean(name));val primary=artists.firstOrNull()?.let(::artistNames).orEmpty()
        val variants=titleVariants(c.title,artists)
        if (variants.none { version(expected)==version(it) }) return Reason.VERSION to null
        val score=titleScore(expected,variants,Regex("[\\u0400-\\u04ff]").containsMatchIn(name))
        if (expected.isBlank() || score==0.0) return Reason.TITLE to null
        val credit=normalize("${c.channel} ${c.title} ${c.artists.joinToString(" ")}")
        if (primary.none { phrase(credit,it) }) return Reason.ARTIST to null
        val channel=channelName(c.channel) in primary
        val bonus=(if(channel) 30 else 0)+(if(c.verified) 5 else 0)
        return Reason.ACCEPTED to Match(c,score+bonus-abs(c.duration-durationMs/1000.0)+ln(1+c.viewCount.coerceAtLeast(0).toDouble())*.02,channel,variants)
    }
    private fun recordingVersions(title: String, album: String): Set<String> {
        val flags = version(normalize(title)).intersect(setOf("acoustic", "live", "remaster", "remastered")).toMutableSet()
        val albumText = normalize(album)
        if (Regex("""\b(?:acoustic|akustika|akusticheskiy|akusticheskaya|akusticheskoe)\b""").containsMatchIn(albumText)) flags += "acoustic"
        if (Regex("""\b(?:remaster|remastered)\b""").containsMatchIn(albumText)) flags += "remaster"
        if (Regex("""^(?:live(?: in| at| from| on|$)|koncert|kontsert)\b""").containsMatchIn(albumText)) flags += "live"
        if (flags.remove("remastered")) flags += "remaster"
        return flags
    }
    internal fun recordingMatches(expectedTitle: String, expectedAlbum: String, actualTitle: String, actualAlbum: String): Boolean =
        recordingVersions(expectedTitle, expectedAlbum) == recordingVersions(actualTitle, actualAlbum)
    internal fun merge(old: Candidate?, fresh: Candidate): Candidate {
        if (old == null) return fresh
        require(old.id == fresh.id)
        return fresh.copy(
            title = fresh.title.ifBlank { old.title },
            channel = fresh.channel.ifBlank { old.channel },
            duration = fresh.duration.takeIf { it.isFinite() && it > 0 } ?: old.duration,
            artists = (old.artists + fresh.artists).distinct(),
            verified = old.verified || fresh.verified,
            viewCount = maxOf(old.viewCount, fresh.viewCount)
        )
    }
    internal fun needsEnrichment(name: String, artists: List<String>, durationMs: Long, c: Candidate): Boolean {
        val missingDuration = !c.duration.isFinite() || c.duration <= 0
        val plausible = if (missingDuration) c.copy(duration = durationMs / 1000.0) else c
        return rejection(name, artists, durationMs, plausible) in setOf(Reason.ARTIST, Reason.ACCEPTED) &&
            (missingDuration || rejection(name, artists, durationMs, c) == Reason.ARTIST)
    }
    internal fun rejection(name: String,artists: List<String>,durationMs: Long,c: Candidate) = match(name,artists,durationMs,c).first
    internal fun artistChannel(c: Candidate,artists: List<String>) = artists.firstOrNull()?.let { primary ->
        channelName(c.channel) in artistNames(primary)
    } == true
    fun choose(name: String,artists: List<String>,durationMs: Long,candidates: List<Candidate>): Candidate? {
        val ranked=candidates.distinctBy {it.id}.mapNotNull {match(name,artists,durationMs,it).second}
            .sortedWith(compareByDescending<Match> {it.score}.thenBy {it.candidate.id})
        val first=ranked.firstOrNull() ?: return null
        val second=ranked.getOrNull(1)
        // Equivalent credited uploads are alternatives, not different recordings by metadata.
        if(second!=null && !first.artistChannel && !second.artistChannel && first.score-second.score<2 &&
            first.signature.intersect(second.signature).isEmpty()) return null
        return first.candidate
    }
}

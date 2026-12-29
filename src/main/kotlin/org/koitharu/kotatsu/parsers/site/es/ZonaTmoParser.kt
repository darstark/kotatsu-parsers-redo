package org.koitharu.kotatsu.parsers.site.es

import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.suspendlazy.getOrNull
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.text.SimpleDateFormat
import java.util.*

/**
 * ZonaTMO (zonatmo.org): the TuMangaOnline catalogue on a redesigned site.
 * Library at /biblioteca, details under a new "zt-hd" header, chapters at /view_uploads/<id>
 * that show every page directly, with no redirect pages in between.
 */
@MangaSourceParser("ZONATMO", "ZonaTMO", "es")
internal class ZonaTmoParser(context: MangaLoaderContext) : PagedMangaParser(
	context,
	source = MangaParserSource.ZONATMO,
	pageSize = 24,
) {

	override val configKeyDomain = ConfigKey.Domain("zonatmo.org")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	private val chapterDateFormat = SimpleDateFormat("dd/MM/yyyy", sourceLocale)

	// Not offered: descending alphabetical order returns no results on the site, and ordering by
	// release date repeats titles from one page on the next.
	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.RATING,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
		)

	override val defaultSortOrder: SortOrder
		get() = SortOrder.POPULARITY

	private val tagsCache = suspendLazy(initializer = ::fetchAvailableTags)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = tagsCache.get(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.PAUSED,
			MangaState.ABANDONED,
		),
		availableContentRating = EnumSet.of(ContentRating.SAFE, ContentRating.ADULT),
		availableDemographics = EnumSet.of(
			Demographic.SHOUNEN,
			Demographic.SHOUJO,
			Demographic.SEINEN,
			Demographic.JOSEI,
			Demographic.KODOMO,
		),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
			ContentType.COMICS,
			ContentType.NOVEL,
			ContentType.ONE_SHOT,
			ContentType.DOUJINSHI,
			ContentType.OTHER,
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = buildString {
			append("https://")
			append(domain)
			append("/biblioteca?_pg=1&page=")
			append(page)
			filter.query?.let {
				append("&title=")
				append(it.urlEncoded())
			}
			append("&order_item=")
			append(
				when (order) {
					SortOrder.POPULARITY -> "likes_count&order_dir=desc"
					SortOrder.NEWEST -> "creation&order_dir=desc"
					SortOrder.ALPHABETICAL -> "alphabetically&order_dir=asc"
					SortOrder.RATING -> "score&order_dir=desc"
					else -> "likes_count&order_dir=desc"
				},
			)
			append("&filter_by=title")
			filter.tags.forEach {
				append("&genders[]=")
				append(it.key)
			}
			// The site takes a single type, demography and status.
			filter.types.firstOrNull()?.let { type ->
				val value = when (type) {
					ContentType.MANGA -> "manga"
					ContentType.MANHWA -> "manhwa"
					ContentType.MANHUA -> "manhua"
					ContentType.COMICS -> "comic"
					ContentType.NOVEL -> "novel"
					ContentType.ONE_SHOT -> "one_shot"
					ContentType.DOUJINSHI -> "doujinshi"
					ContentType.OTHER -> "oel"
					else -> null
				}
				if (value != null) append("&type=").append(value)
			}
			filter.demographics.firstOrNull()?.let { demographic ->
				val value = when (demographic) {
					Demographic.SHOUNEN -> "shounen"
					Demographic.SHOUJO -> "shoujo"
					Demographic.SEINEN -> "seinen"
					Demographic.JOSEI -> "josei"
					Demographic.KODOMO -> "kodomo"
					else -> null
				}
				if (value != null) append("&demography=").append(value)
			}
			filter.states.firstOrNull()?.let { state ->
				val value = when (state) {
					MangaState.ONGOING -> "ongoing"
					MangaState.FINISHED -> "completed"
					MangaState.PAUSED -> "hiatus"
					MangaState.ABANDONED -> "cancelled"
					else -> null
				}
				if (value != null) append("&status=").append(value)
			}
			filter.contentRating.oneOrThrowIfMany()?.let {
				append("&erotic=")
				append(if (it == ContentRating.ADULT) "true" else "false")
			}
		}
		val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
		return doc.select("div.element").mapNotNull { item ->
			val href = item.selectFirst("a")?.attrAsRelativeUrl("href") ?: return@mapNotNull null
			val title = item.selectFirst("h4.text-truncate")?.let { it.attr("title").ifEmpty { it.text() } }
				?: return@mapNotNull null
			val thumb = item.selectFirst("div.thumbnail")
			Manga(
				id = generateUid(href),
				title = title,
				altTitles = emptySet(),
				url = href,
				publicUrl = href.toAbsoluteUrl(domain),
				rating = item.selectFirst("span.score")?.text()?.toFloatOrNull()?.div(10f) ?: RATING_UNKNOWN,
				contentRating = if (item.selectFirst(".book-meta-mature") != null) ContentRating.ADULT else null,
				coverUrl = thumb?.attrAsAbsoluteUrlOrNull("data-bg")
					?: item.selectFirst("img.cover-bg-img")?.attrAsAbsoluteUrlOrNull("src"),
				tags = emptySet(),
				state = parseStatus(item.selectFirst(".book-meta-status")?.text()),
				authors = emptySet(),
				source = source,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain), getRequestHeaders()).parseHtml()
		val header = doc.selectFirstOrThrow("header.zt-hd")
		// Tags on this page are links by name; filtering needs the numeric ids from the library form.
		val knownTags = tagsCache.getOrNull().orEmpty().associateBy { it.title.lowercase(sourceLocale) }
		val tags = header.select("a.zt-hd__genre").mapNotNullToSet { a ->
			val name = a.text().trim()
			knownTags[name.lowercase(sourceLocale)]
		}
		val altTitles = header.selectFirst("p.zt-hd__alt")?.text()
			?.split(';')
			?.map { it.trim() }
			?.filter { it.isNotEmpty() && !it.equals(manga.title, ignoreCase = true) }
			?.toSet()
			.orEmpty()
		val rating = header.selectFirst("ul.zt-hd__stats li b")?.text()?.trim()?.toFloatOrNull()?.div(10f)
		return manga.copy(
			title = header.selectFirst("h1.zt-hd__title")?.text()?.trim() ?: manga.title,
			altTitles = altTitles,
			description = header.selectFirst("#manga-synopsis")?.html(),
			largeCoverUrl = header.selectFirst(".zt-hd__cover img")?.attrAsAbsoluteUrlOrNull("src"),
			tags = tags,
			state = parseStatus(header.selectFirst(".zt-hd__state")?.text()) ?: manga.state,
			rating = rating ?: manga.rating,
			chapters = parseChapters(doc.select("li.upload-link")),
		)
	}

	/**
	 * Each item is one chapter number, with one row per upload (version) of it; the site lists them newest first.
	 * Only the first version of each chapter is taken: splitting versions into branches by group would scatter
	 * one manga's chapters over several branches, as most chapters have a single upload with or without a group.
	 */
	private fun parseChapters(items: List<Element>): List<MangaChapter> {
		val chapters = ChaptersListBuilder(items.size)
		val seenNumbers = HashSet<Float>(items.size)
		for (item in items.asReversed()) {
			val number = item.attr("data-chapter-number").toFloatOrNull() ?: -1f
			if (number >= 0f && !seenNumbers.add(number)) continue
			val row = item.selectFirst(".chapter-detail a[href*=/view_uploads/]") ?: continue
			val href = row.attrAsRelativeUrl("href")
			val container = row.parent()
			chapters.add(
				MangaChapter(
					id = generateUid(href),
					title = item.selectFirst("span.chapter-number")?.text()?.trim(),
					number = number,
					volume = 0,
					url = href,
					scanlator = container?.selectFirst("a[href*=/groups/]")?.text()?.trim(),
					branch = null,
					uploadDate = chapterDateFormat.parseSafe(container?.selectFirst("span.text-muted")?.text()?.trim()),
					source = source,
				),
			)
		}
		return chapters.toList()
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain), getRequestHeaders()).parseHtml()
		return doc.select("img.reader-image").mapNotNull { img ->
			val url = img.attrAsAbsoluteUrlOrNull("data-src") ?: img.attrAsAbsoluteUrlOrNull("src")
				?: return@mapNotNull null
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/biblioteca", getRequestHeaders()).parseHtml()
		return doc.select("div#books-genders input[name=genders[]]").mapNotNullToSet { input ->
			val id = input.attr("value").ifEmpty { return@mapNotNullToSet null }
			val label = doc.selectFirst("label[for=${input.id()}]")?.text()?.trim()
				?: return@mapNotNullToSet null
			MangaTag(title = label.toTitleCase(sourceLocale), key = id, source = source)
		}
	}

	private fun parseStatus(status: String?): MangaState? {
		val s = status?.lowercase(sourceLocale) ?: return null
		return when {
			"emisión" in s || "publicándose" in s || "en curso" in s -> MangaState.ONGOING
			"finalizado" in s || "completado" in s -> MangaState.FINISHED
			"pausa" in s || "hiatus" in s -> MangaState.PAUSED
			"cancelado" in s -> MangaState.ABANDONED
			else -> null
		}
	}
}

# Ranking sources and provenance

The screen displays independent source rankings. It does not estimate sales,
combine scores across sources, or imply that first place represents the same
sales volume across platforms. Physical rankings describe a single retailer or
retailer group, not Japan's entire physical market.

Every section records its statistical period, source date (when available),
actual app capture time in Japan time, source name and article URL, category
scope, ranking method, and completeness limitations. A source publication or
capture date is not a claim that the platform officially finalized a ranking.
The app refresh time is displayed separately.

| Source | Interpretation |
| --- | --- |
| [Proclivity-DB](https://proclivity-db.com/) | Third-party preservation of FANZA actress rankings. Its first-of-month observation is attributed to the source. The platform's formula and sales figures are not disclosed. |
| [The JAV Actress Wire](https://blog.kskjapan-store.com/rankings/) | Fallback actress Top 20, explicitly labeled as citing Proclivity-DB. It is not an independent validation of that source or a full Top 100. |
| [neoero](https://neoero.net/) | Latest article explicitly marked final by its publisher, selected by month rather than archive order. The app still labels the aggregation method unverified and the result as a trend, not official calendar-month sales. Current provisional articles are excluded. |
| [FANZAFANS3D monthly archive](https://fanzafans.jp/3d/rank/monthly) | Month-end evaluation reference snapshots covering works released within 180 days. This is not an official monthly sales ranking or a 30-day sales window. Video, amateur video, video VR, and amateur VR are separate sections. |
| [Shiroutowiki MGS monthly archive](https://shiroutowiki.work/ranking/) | Third-party monthly articles with links to MGS products. Supports legacy tables and newer product cards. The website's name does not restrict the list to amateur content. Full-platform coverage and category inclusion are not independently established. Only published ranks are shown; Top 10 is not expanded to Top 50. |
| [Nobunaga](https://www.e-nobunaga.com/blog/dvd/) | Official selected introductions from a retailer-group DVD ranking. Original rank gaps remain. Announcement month is distinguished from an undisclosed sales period. |
| [Tokyo Shoten](https://tyokyosyoten-lepton.com/adult_dvd_ranking/) | Official retailer DVD ranking. Ranking period is parsed only from ranking-specific headings, never individual product release dates. |
| [Kaitorimax](http://www.kaitorimax.com/ranking/ranking.html) | Official retailer ranking. The period remains unknown unless explicitly supplied by the source. |

## Edition handling

FANZAFANS3D category and VR separation precedes edition handling. Exactly one
ordinary version and one `特典映像収録版` version may be grouped when their title
(after removing that edition marker and whitespace), performer, and maker match.
Other same-name products remain separate. A group keeps the better original
rank and lists both original ranks. Sales are never summed and remaining ranks
are never renumbered. Debut and compilation flags are title-based indicators.
Top 20 inputs may therefore produce fewer than 20 displayed entries.

## Updates, failures, and historical snapshots

Connected background work runs approximately every 24 hours, subject to Android
scheduling. The user can also refresh manually. This does not guarantee a fetch
on the first day of a month, and the UI never claims such a capture occurred.

A failed source keeps the last successful section with its original capture
date, period, source URL, and items, plus an explicit update warning. A response
for an older month cannot silently replace a newer saved month. Legacy caches
without provenance are labeled as such and refreshed immediately.

The first successful capture of each known source/month is retained locally,
up to 24 months per section, for the historical-period selector. Subsequent
refreshes do not rewrite that historical capture. FANZAFANS3D's displayed monthly
snapshot is also kept fixed after its first successful local capture. Months
that the device has never captured are not invented. Rankings without a known
month are not assigned a guessed historical month.

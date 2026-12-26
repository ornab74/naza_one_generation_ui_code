package com.qroadscan.nazacam

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

internal object MileageReports {
    val io = Executors.newSingleThreadExecutor()

    fun prepare(context: android.content.Context, args: Map<*, *>): File {
        val type = args["format"]
        require(type in listOf("csv", "pdf", "gps"))
        val ext = if (type == "pdf") "pdf" else "csv"
        val name = when {
            type == "gps" -> "clip-gps"
            args["all"] == true -> "mileage-all"
            else -> "mileage-" + LocalDate.parse(args["from"].toString())
        }
        val cache = File(context.cacheDir, "naza-exports").apply { check(isDirectory || mkdirs()) }
        val cutoff = System.currentTimeMillis() - 86400000L
        cache.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
        val folder = File(cache, UUID.randomUUID().toString()).apply { check(mkdir()) }
        val file = File(folder, "naza-$name.$ext")
        try {
            file.outputStream().buffered().use { write(Mileage.store(context), args, it) }
            return file
        } catch (e: Exception) {
            folder.deleteRecursively()
            throw e
        }
    }

    private fun miles(row: JSONObject) = row.getDouble("meters") / TripMeter.METERS_PER_MILE
    private fun number(value: Double) = String.format(Locale.US, "%,.2f", value)
    private fun decimal(value: Double) = String.format(Locale.US, "%.2f", value)
    private fun flags(row: JSONObject): String = buildList {
        if (!row.optBoolean("closed")) add("Interrupted")
        if (row.optInt("fixes") < 2) add("Too few GPS fixes")
        if (row.optInt("gaps") > 0) add("GPS gaps")
        if (row.optInt("pauses") > 0) add("Paused")
        if (row.optString("destination").isBlank() || row.optString("purpose").isBlank()) add("Missing details")
    }.joinToString(" / ")

    private fun cell(value: String): String {
        val text = value.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
        val safe = if (text.trimStart().firstOrNull() in listOf('=', '+', '-', '@')) "'$text" else text
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }

    private fun write(store: MileageStore, args: Map<*, *>, out: OutputStream) {
        val type = args["format"]
        if (type == "gps") {
            val writer = out.bufferedWriter()
            writer.write("Time UTC,Latitude,Longitude,Accuracy meters,Speed mph\r\n")
            var count = 0
            store.fixes(args["session"].toString(), (args["from"] as Number).toLong(),
                (args["to"] as Number).toLong()) { point ->
                val time = Instant.ofEpochMilli(point.getLong("time"))
                val speed = if (point.has("mph")) decimal(point.getDouble("mph")) else ""
                writer.write("$time,${point.getDouble("lat")},${point.getDouble("lon")},${point.getDouble("accuracy")},$speed\r\n")
                count++
            }
            check(count > 0) { "No paired GPS readings for this clip." }
            writer.flush()
            return
        }
        val from = LocalDate.parse(args["from"].toString())
        val until = LocalDate.parse(args["until"].toString())
        val all = args["all"] == true
        val year = if (all) "All years" else from.year.toString()
        val driver = args["driver"]?.toString().orEmpty().trim().take(55)
        val active = Mileage.snapshot["id"]
        val trips = store.trips().filter { it.getString("id") != active }.flatMap { row ->
            val daily = row.getJSONObject("daily")
            daily.keys().asSequence().mapNotNull { day ->
                val date = LocalDate.parse(day)
                if (!all && (date < from || date >= until)) null
                else JSONObject(row.toString()).put("day", day).put("meters", daily.getDouble(day))
            }.toList()
        }.sortedWith(compareBy({ it.getString("day") }, { it.getString("start") }))
        check(trips.isNotEmpty()) { "No finished trips in $year" }
        if (type == "pdf") pdf(out, trips, from, until, driver) else {
            val writer = out.bufferedWriter()
            writer.write("\uFEFFDriver,Trip ID,Date,Trip start,Trip end,Vehicle,Platform,Category,Destination,Business purpose,Odometer start,Odometer end,GPS miles on date,Running miles,Source,Pauses,GPS gaps,Notes\r\n")
            var cumulative = 0.0
            for (row in trips) {
                cumulative += miles(row)
                val columns = listOf(driver) + listOf("id", "day", "start", "end", "vehicle", "platform", "category",
                    "destination", "purpose", "odoStart", "odoEnd").map { row.optString(it) } +
                    listOf(decimal(miles(row)), decimal(cumulative), row.optString("source"), row.optString("pauses"),
                        row.optString("gaps"), flags(row))
                writer.write(columns.joinToString(",") { cell(it) } + "\r\n")
            }
            writer.flush()
        }
    }

    // Letter-size vector pages, with all distances shown in miles.
    private fun pdf(out: OutputStream, rows: List<JSONObject>, from: LocalDate, until: LocalDate, driver: String) {
        val year = from.year.toString()
        val period = "$from  –  ${until.minusDays(1)}"
        val navy = Color.rgb(15, 38, 60)
        val teal = Color.rgb(0, 109, 105)
        val slate = Color.rgb(74, 95, 114)
        val pale = Color.rgb(238, 245, 247)
        val amber = Color.rgb(144, 76, 5)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val date = DateTimeFormatter.ofPattern("MMM d", Locale.US)
        val time = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
        val pages = rows.chunked(7)
        val total = rows.sumOf { miles(it) }
        val business = rows.filter { it.optString("category") == "Business" }.sumOf { miles(it) }
        val review = rows.filter { it.optString("category") == "Review" }.sumOf { miles(it) }
        var running = 0.0
        val doc = PdfDocument()
        try {
            for ((pageIndex, group) in pages.withIndex()) {
                val page = doc.startPage(PdfDocument.PageInfo.Builder(612, 792, pageIndex + 1).create())
                try {
                    val c: Canvas = page.canvas
                    fun box(left: Int, top: Int, right: Int, bottom: Int, color: Int) {
                        paint.color = color
                        c.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), paint)
                    }
                    fun line(value: String, x: Int, y: Int, width: Int, size: Float = 10f,
                        color: Int = navy, bold: Boolean = false, right: Boolean = false) {
                        paint.color = color
                        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        paint.textSize = size
                        paint.textAlign = if (right) Paint.Align.RIGHT else Paint.Align.LEFT
                        val text = value.replace('\n', ' ').trim()
                        val count = paint.breakText(text, true, width.toFloat(), null)
                        val shown = if (count < text.length) text.take((count - 2).coerceAtLeast(0)) + "…" else text
                        c.drawText(shown, x.toFloat(), y.toFloat(), paint)
                    }
                    box(0, 0, 612, 91, navy)
                    box(0, 89, 612, 93, Color.rgb(46, 205, 182))
                    line("NAZA CAM    /    DRIVER RECORDS", 30, 24, 410, 9f, Color.rgb(115, 232, 218), true)
                    line("Mileage log", 30, 54, 380, 24f, Color.WHITE, true)
                    line(driver.ifBlank { "Driver __________________________" }, 30, 75, 420, 10f, Color.WHITE)
                    line(year, 580, 54, 125, 27f, Color.WHITE, true, true)
                    val labels = listOf("LOGGED MILES", "MARKED BUSINESS", "TO REVIEW")
                    for ((index, value) in listOf(total, business, review).withIndex()) {
                        val x = 30 + index * 187
                        box(x, 110, x + 178, 165, pale)
                        line(labels[index], x + 11, 127, 157, 9f, slate, true)
                        line(number(value), x + 11, 152, 157, 19f, listOf(navy, teal, amber)[index], true)
                    }
                    line("$period    /    LOCAL TIME", 30, 187, 235, 9f, slate, true)
                    line("GPS distances    •    Odometer readings entered by driver", 582, 187, 323, 9f, slate, false, true)
                    box(30, 198, 582, 220, navy)
                    line("DATE / TIME", 38, 213, 86, 8.5f, Color.WHITE, true)
                    line("SERVICE / CAR", 131, 213, 112, 8.5f, Color.WHITE, true)
                    line("DESTINATION / PURPOSE", 245, 213, 230, 8.5f, Color.WHITE, true)
                    line("MILES", 574, 213, 72, 8.5f, Color.WHITE, true, true)
                    for ((index, row) in group.withIndex()) {
                        val y = 220 + index * 68
                        val start = OffsetDateTime.parse(row.getString("start"))
                        val end = OffsetDateTime.parse(row.getString("end"))
                        if (index % 2 == 1) box(30, y, 582, y + 68, pale)
                        val day = LocalDate.parse(row.getString("day"))
                        running += miles(row)
                        line(day.format(date), 38, y + 17, 90, 11f, navy, true)
                        val first = if (day == start.toLocalDate()) start.format(time) else "00:00"
                        val last = if (day == end.toLocalDate()) end.format(time) else "24:00"
                        line("$first – $last", 38, y + 34, 90, 9f, slate)
                        line(row.optString("source"), 38, y + 50, 90, 8f, slate)
                        line(row.optString("platform"), 131, y + 17, 110, 10f, navy, true)
                        line(row.optString("vehicle").ifBlank { "Vehicle —" }, 131, y + 34, 110, 9f, slate)
                        val a = row.optString("odoStart")
                        val b = row.optString("odoEnd")
                        line(if (a.isEmpty()) "Odo —" else "$a → $b", 131, y + 50, 110, 8.5f, slate)
                        line(row.optString("destination").ifBlank { "Add destination" }, 245, y + 17, 242, 10f, navy, true)
                        line(row.optString("purpose").ifBlank { "Add purpose" }, 245, y + 34, 242, 9f, slate)
                        line(flags(row), 245, y + 50, 242, 8f, amber)
                        line(number(miles(row)), 574, y + 17, 80, 12f, teal, true, true)
                        val category = row.getString("category")
                        line(category, 574, y + 35, 80, 9f, if (category == "Review") amber else slate, true, true)
                        line("YTD " + number(running), 574, y + 50, 80, 8f, slate, false, true)
                    }
                    box(30, 706, 582, 707, Color.LTGRAY)
                    line("Review gaps and trip classifications. Keep separate year-opening and year-closing odometer readings.",
                        30, 726, 552, 9f, slate)
                    line("Miles are split by local date. See CSV for full text. This report does not calculate a deduction.",
                        30, 740, 552, 9f, slate)
                    line("NAZA CAM     /     $period", 30, 767, 350, 9f, teal, true)
                    line("${pageIndex + 1}   /   ${pages.size}", 582, 767, 95, 9f, slate, true, true)
                } finally {
                    doc.finishPage(page)
                }
            }
            doc.writeTo(out)
        } finally {
            doc.close()
        }
    }
}

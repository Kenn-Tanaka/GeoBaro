package jp.geobaro.app

import org.junit.Assert.*
import org.junit.Test

class WeatherTest {
    @Test fun fixMustFollowRequestAndBeRecent() {
        val start = 100_000_000_000L
        assertFalse(acceptFix(start, start-1, start, 5f, 500f))
        assertFalse(acceptFix(start, start+1, start, 5f, 500f))
        assertTrue(acceptFix(start, start, start+5_000_000_000L, 5f, 500f))
        assertFalse(acceptFix(start, start, start+5_000_000_001L, 5f, 500f))
    }

    @Test fun accuracyLimitsDependOnUse() {
        assertTrue(acceptFix(1, 2, 3, 50f, 50f))
        assertFalse(acceptFix(1, 2, 3, 51f, 50f))
        assertTrue(acceptFix(1, 2, 3, 51f, 500f))
        assertFalse(acceptFix(1, 2, 3, Float.NaN, 500f))
    }

    @Test fun observationAgeBoundaries() {
        fun status(seconds: Long) = observationStatus(java.time.Duration.ofSeconds(seconds))
        assertEquals(ObservationStatus.FUTURE, status(-121))
        assertEquals(ObservationStatus.FRESH, status(-120))
        assertEquals(ObservationStatus.FRESH, status(1800))
        assertEquals(ObservationStatus.DELAYED, status(1801))
        assertEquals(ObservationStatus.DELAYED, status(5400))
        assertEquals(ObservationStatus.EXPIRED, status(5401))
    }

    @Test fun pressureMedianSuppressesAnOutlierAndFollowsSustainedSteps() {
        val filter = PressureFilter()
        fun sample(i: Int, pressure: Double) = PressureSample(pressure,i*500_000_000L)
        repeat(4) { assertNull(filter.add(sample(it,1010.0))) }
        assertEquals(sample(4,1010.0),filter.add(sample(4,1050.0)))
        assertEquals(sample(5,1010.0),filter.add(sample(5,1010.0)))
        for (i in 6..15) filter.add(sample(i,1009.0))
        assertEquals(sample(16,1009.0),filter.add(sample(16,1009.0)))
    }

    @Test fun pressureMedianRestartsAfterGapOrPause() {
        val filter = PressureFilter()
        fun sample(i: Int) = PressureSample(1013.0,i*500_000_000L)
        for (i in 0..3) filter.add(sample(i))
        assertNotNull(filter.add(sample(4)))
        assertFalse(sample(4).isFresh(sample(9).elapsedNanos))
        assertNull(filter.add(sample(9)))
        for (i in 10..12) filter.add(sample(i))
        filter.clear()
        assertNull(filter.add(sample(13)))
    }

    @Test fun validatesManuallyEnteredLocalPressure() {
        assertEquals(1001.25,parseLocalPressure(" 1001.25 ")!!,0.0)
        assertEquals(1001.25,parseLocalPressure("1001,25")!!,0.0)
        assertNull(parseLocalPressure("101325"))
        assertNull(parseLocalPressure("NaN"))
        assertNull(parseLocalPressure(""))
    }

    @Test fun altitudeReferenceMustBeNearMeasurementTime() {
        val measured = java.time.Instant.parse("2026-01-01T15:05:00Z")
        assertTrue(isAltitudeReferenceFresh(measured.minusSeconds(30 * 60),measured))
        assertFalse(isAltitudeReferenceFresh(measured.minusSeconds(30 * 60 + 1),measured))
        assertFalse(isAltitudeReferenceFresh(measured.plusSeconds(121),measured))
    }

    @Test fun parsesOnlySupportedCoordinateInput() {
        val osaka = Point(34.6937,135.5023)
        assertEquals(osaka,coordinateInput(" 34.6937、135.5023 "))
        assertEquals(osaka,coordinateInput("34.6937，135.5023"))
        assertNull(coordinateInput("大阪駅"))
        assertNull(coordinateInput("135.5023,34.6937"))
        assertNull(coordinateInput("NaN,135.5023"))
    }

    @Test fun observationAgeHandlesArchiveMidnightAndTimeZone() {
        val date = java.time.LocalDate.of(2026,1,1)
        val now = date.plusDays(1).atTime(0,5).atZone(jst)
        assertEquals(5L,observationAgeMinutes(date,"24:00",now))
        assertEquals(35L,observationAgeMinutes(date,"23:30",now.withZoneSameInstant(java.time.ZoneOffset.UTC)))
    }

    @Test fun archiveKeepsCoverageDetailsAndReadsOlderResults() {
        val saved = example()
        val present = saved.copy(report=saved.report.copy(partial=true,requestFailed=true,expectedRows=24))
        assertEquals(present,SavedDay.decode(present.encode()))
        val older = present.encode().apply {
            remove("requestFailed")
            remove("expectedRows")
        }
        val decoded = SavedDay.decode(older).report
        assertTrue(decoded.partial)
        assertFalse(decoded.requestFailed)
        assertNull(decoded.expectedRows)
    }

    private fun changes(vararg values:Int):List<Sample> {
        val t=java.time.LocalDate.of(2026,1,1).atTime(22,0)
        return values.mapIndexed { i,v -> Sample(t.plusHours(i.toLong()),v.toDouble(),60) }
    }
    @Test fun rankWithoutDoubleCounting() {
        val data=changes(1014,1012,1009,1004,1003,1005,1008)
        val windows=rankedChanges(data,3)
        assertEquals(listOf(-10.0,4.0),windows.map { it.delta })
        assertEquals(data.first(),windows.first().start)
        assertEquals(data[3],windows.first().end)
    }
    @Test fun excludeMissingIntermediateSamples() {
        val data=changes(1000,1002,1003,1004)
        assertTrue(rankedChanges(data.filterIndexed { i,_ -> i!=1 },3).isEmpty())
        assertTrue(rankedChanges(changes(10,10,10,10),3).isEmpty())
    }
    @Test fun limitRankingAndExport() {
        val windows=rankedChanges(changes(0,10,8,14,10,20,0,5,0),1)
        assertEquals(listOf(-20.0,-5.0,-4.0,10.0,10.0,6.0),windows.map { it.delta })
        val csv=changesCsv(listOf(example()),windows,"横浜",Metric.HUMIDITY,1)
        assertTrue(csv.contains("変化量(ポイント)"))
        assertTrue(csv.contains("上昇,1,2026-01-01 22:00,2026-01-01 23:00"))
        assertFalse(csv.contains("緯度"))
    }
    @Test fun tenMinuteDataAcrossMidnight() {
        val start=java.time.LocalDate.of(2025,12,31).atTime(23,0)
        val data=List(7) { Sample(start.plusMinutes(it*10L),it.toDouble(),10) }
        assertEquals(6.0,rankedChanges(data,1).single().delta,0.001)
    }
    @Test fun timelineMidnightAndChange() {
        val day=java.time.LocalDate.of(2024,2,29)
        val hourly=DailySummary(day,60,false,2,mapOf("23:00" to 1011.0,"24:00" to 1010.0))
        val live=DailySummary(day.plusDays(1),10,false,2,mapOf("00:00" to 1010.1,"00:10" to 1009.9))
        val series=timeline(listOf(live,hourly))
        assertEquals(3,series.size)
        assertEquals("2024-03-01T00:00",series[1].time.toString())
        assertEquals(1010.0,series[1].value,0.001)
        assertTrue(series[2].follows(series[1]))
        val byTime=series.associateBy { it.time }
        assertEquals(-1.0,series[1].change(1,byTime)!!,0.001)
        assertNull(series[2].change(1,byTime))
    }
    @Test fun timelineGapsAndCsv() {
        val saved=example()
        val a=DailySummary(saved.day,60,true,1,mapOf("11:00" to 63.0))
        val b=a.copy(day=saved.day.plusDays(1),samples=mapOf("11:00" to 66.0))
        val rows=timeline(listOf(a,b))
        assertFalse(rows.last().follows(rows.first()))
        val csv=timelineCsv(listOf(saved),rows,"横浜",Metric.HUMIDITY)
        assertTrue(csv.contains("24時間差(ポイント)"))
        assertTrue(csv.contains("横浜,66.000,60,,,,3.000,"))
        assertFalse(csv.contains("緯度"))
    }
    @Test fun tenMinuteGapAtMidnight() {
        val midnight=java.time.LocalDate.of(2026,1,1).atStartOfDay()
        val prev=Sample(midnight.minusMinutes(10),1.0,10)
        val next=Sample(midnight,2.0,60)
        assertTrue(next.follows(prev))
        assertFalse(next.follows(prev.copy(time=midnight.minusMinutes(20))))
    }
    @Test fun batchSkipsExistingAtSamePoint() {
        val a=example()
        val other=a.copy(point=Point(34.0,135.0),day=a.day.minusDays(1))
        val plan=planDays(a.point,a.day,3,listOf(a,other),a.day.plusDays(1))
        assertEquals(listOf(a.day.minusDays(1),a.day.minusDays(2)),plan.pending)
        assertEquals(1,plan.skipped)
        assertEquals(ARCHIVE_LIMIT-2,plan.slots)
        assertTrue(plan.fits)
    }
    @Test fun batchChecksCapacityBeforeLoading() {
        val a=example()
        val saved=List(ARCHIVE_LIMIT-1) { a.copy(day=a.day.minusDays(it+5L)) }
        assertFalse(planDays(a.point,a.day,2,saved,a.day.plusDays(1)).fits)
        assertTrue(planDays(a.point,a.day,1,saved,a.day.plusDays(1)).fits)
    }
    @Test fun atCapacityBatchCanStillRetryAnIncompleteRecord() {
        val a=example().let { it.copy(report=it.report.copy(partial=true)) }
        val saved=listOf(a)+List(ARCHIVE_LIMIT-1) { a.copy(day=a.day.minusDays(it+5L)) }
        val plan=planDays(a.point,a.day,1,saved,a.day.plusDays(1),includePartial=true)
        assertTrue(plan.fits)
        assertEquals(0,plan.newCount)
        assertEquals(a,plan.retries[a.day])
        assertFalse(planDays(a.point,a.day,2,saved,a.day.plusDays(1),includePartial=true).fits)
    }

    @Test fun retryRetainsOldResultUnlessCoverageImproves() {
        val source=example()
        val a=source.copy(report=source.report.copy(partial=true))
        val row=a.report.rows.first()
        val better=a.copy(report=a.report.copy(rows=a.report.rows+row.copy(time="12:00")))
        assertTrue(canReplaceAfterRetry(a,better))
        assertFalse(canReplaceAfterRetry(a,a))
        assertFalse(canReplaceAfterRetry(a,better.copy(report=better.report.copy(requestFailed=true))))
        assertFalse(canReplaceAfterRetry(a,better.copy(report=better.report.copy(rows=listOf(row.copy(time="12:00"))))))
    }

    @Test fun onlyFullHourlyArchiveCanReplaceARealtimeSnapshot() {
        val a=example().copy(interval=10)
        val row=a.report.rows.first()
        val rows=(1..24).map { row.copy(time=it.toString().padStart(2,'0')+":00") }
        val hourly=a.copy(interval=60,report=a.report.copy(rows=rows,partial=false))
        assertTrue(canReplaceAfterRetry(a,hourly))
        assertFalse(canReplaceAfterRetry(a,hourly.copy(report=hourly.report.copy(partial=true))))
        assertFalse(canReplaceAfterRetry(a,hourly.copy(report=hourly.report.copy(rows=rows.dropLast(1)))))
    }

    @Test fun backupRoundTripAtExpandedCapacity() {
        val entry=example()
        val backup=Backup(emptyMap(),List(ARCHIVE_LIMIT) { entry.copy(day=entry.day.minusDays(it.toLong())) })
        assertEquals(backup,decodeBackup(backup.encode()))
    }
    @Test(expected=IllegalArgumentException::class) fun batchRejectsToday() {
        val a=example()
        planDays(a.point,a.day,3,emptyList(),a.day)
    }
    @Test fun batchCanResumeAcrossLeapDay() {
        val a=example().copy(day=java.time.LocalDate.of(2024,3,1))
        val plan=planDays(a.point,a.day,3,listOf(a),a.day.plusDays(1))
        assertEquals("2024-02-29",plan.pending.first().toString())
        assertEquals(2,plan.pending.size)
    }
    @Test fun dailyCommonTimes() {
        val a=example()
        val row=a.report.rows.first()
        val b=a.copy(day=a.day.plusDays(1),interval=10,report=a.report.copy(rows=listOf(
            row.copy(local=999.0),row.copy(time="10:10",local=1001.0))))
        val days=listOf(b,a)
        val all=dailySummaries(days,null,Metric.PRESSURE,false)
        assertEquals(a.day,all.first().day)
        assertEquals(144,all.last().expected)
        assertEquals(1000.0,all.last().mean!!,0.001)
        val common=dailySummaries(days,null,Metric.PRESSURE,true)
        assertEquals(2,common.last().available)
        assertEquals(setOf("10:00"),common.first().samples.keys)
        assertEquals(999.0,common.last().mean!!,0.001)
        assertTrue(dailyCsv(days,common,null,Metric.PRESSURE,true).contains("共通時刻,10,2,144,1"))
    }
    @Test fun dailyGapsAndZeroHumidity() {
        val a=example()
        val row=a.report.rows.first()
        val b=a.copy(day=a.day.plusDays(1),report=a.report.copy(rows=listOf(
            row.copy(sources=listOf(row.sources.first().copy(humidity=0.0))))))
        val days=listOf(a,b)
        val all=dailySummaries(days,"東京",Metric.HUMIDITY,false)
        assertNull(all.first().mean)
        assertEquals(0.0,all.last().mean!!,0.001)
        assertFalse(dailyCsv(days,all,"東京",Metric.HUMIDITY,false).contains("緯度"))
        assertTrue(dailySummaries(days,"東京",Metric.HUMIDITY,true).all { it.samples.isEmpty() })
    }
    @Test(expected=IllegalArgumentException::class) fun dailyDifferentLocations() {
        val a=example()
        dailySummaries(listOf(a,a.copy(point=Point(34.0,137.0))),null,Metric.PRESSURE,false)
    }
    @Test fun compareStationObservations() {
        val a=example()
        fun day(days:Long,h:Double?,temp:Double):SavedDay {
            val site=Source("横浜",28.0,1012.0,1009.0,temp,h)
            return a.copy(day=a.day.minusDays(days),report=a.report.copy(offset=days*50.0,
                rows=listOf(a.report.rows.first().copy(sources=listOf(site)),a.report.rows.last())))
        }
        val left=day(0,0.0,3.0)
        val right=day(1,56.0,-1.0)
        assertEquals(listOf("東京","横浜"),sharedStations(left,right))
        assertEquals(4.0,differences(left,right,"横浜",Metric.TEMP).single().delta,0.001)
        assertTrue(differences(left,day(2,null,0.0),"横浜",Metric.HUMIDITY).isEmpty())
        val pairs=differences(left,right,"横浜",Metric.HUMIDITY)
        assertEquals(-56.0,pairs.single().delta,0.001)
        val csv=comparisonCsv(left,right,pairs,"横浜",Metric.HUMIDITY)
        assertTrue(csv.contains("A湿度(%),B湿度(%),A−B(ポイント)"))
        assertTrue(csv.contains("10:00,横浜,0.000,56.000,-56.000"))
        assertFalse(csv.contains("緯度"))
    }
    @Test fun compareSeaWithoutAltitudeAdjustment() {
        val a=example()
        val b=a.copy(day=a.day.minusDays(1),report=a.report.copy(offset=100.0))
        assertTrue(differences(a,b,null,Metric.SEA).all { it.delta==0.0 })
        assertTrue(differences(a,b,"存在しない局",Metric.PRESSURE).isEmpty())
    }
    @Test fun stationMetricSelection() {
        val site=Source("横浜",24.0,1010.0,1006.5,14.0,0.0)
        val r=example().report.rows.first().copy(sources=listOf(site))
        assertEquals(r.local,Metric.PRESSURE.value(r,null)!!,0.001)
        assertEquals(1006.5,Metric.PRESSURE.value(r,"横浜")!!,0.001)
        assertEquals(0.0,Metric.HUMIDITY.value(r,"横浜")!!,0.001)
        assertNull(Metric.HUMIDITY.value(r,null))
        assertNull(Metric.TEMP.value(r,"東京"))
        val next=r.copy(time="11:00",sources=listOf(site.copy(temperature=12.0)))
        assertEquals(-2.0,deltaAt(listOf(r,next),next,1) { Metric.TEMP.value(it,"横浜")!! }!!,0.001)
    }
    @Test fun exportChosenStationOnly() {
        val a=example()
        val r=a.report.rows.first()
        val b=r.copy(sources=r.sources+Source("横浜",28.5,1011.2,1007.8,11.0,80.0))
        val data=a.report.copy(rows=listOf(b,a.report.rows.last()))
        val csv=table(a.day,a.point,0.0,data,true,"横浜")
        assertTrue(csv.contains("10:00,横浜,28.50,1007.80,1011.20,11.00,80,"))
        assertTrue(csv.contains("11:00,横浜,,,,,,"))
        assertFalse(csv.contains("東京"))
        assertFalse(csv.contains("緯度"))
        assertTrue(table(a.day,a.point,0.0,data,false,"横浜").contains("10:00\t横浜\t28.50"))
    }
    @Test fun backupRoundTripAndMerge() {
        val key="35.000000,139.000000"
        val place="""{"name":"自宅","height":"0","manual":"","query":"東京","zoom":14,"layer":"std"}"""
        val a=example()
        val b=a.copy(day=a.day.minusDays(1))
        val backup=Backup(mapOf(key to place),listOf(a,b))
        val decoded=decodeBackup(backup.encode())
        assertEquals("自宅",org.json.JSONObject(decoded.places.getValue(key)).getString("name"))
        assertEquals(backup.reports,decoded.reports)
        val newItems=decoded.additions(Backup(mapOf(key to "既存"),listOf(a)))
        assertEquals(Backup(emptyMap(),listOf(b)),newItems)
        assertEquals(0,decoded.additions(backup).count)
    }
    @Test(expected=IllegalArgumentException::class) fun rejectInvalidZoom() {
        val bad="""{"name":"自宅","height":"0","manual":"","zoom":99,"layer":"std"}"""
        decodeBackup(Backup(mapOf("35.000000,139.000000" to bad),emptyList()).encode())
    }
    @Test(expected=IllegalArgumentException::class) fun rejectBrokenTime() {
        val a=example()
        val bad=a.copy(report=a.report.copy(rows=listOf(a.report.rows.first().copy(time="99:00"))))
        decodeBackup(Backup(emptyMap(),listOf(bad)).encode())
    }
    @Test fun absolutePeakAndGaps() {
        val rows=listOf(Difference("01:00",1012.0,1010.0),Difference("24:00",1006.0,1010.0))
        assertEquals("24:00",largestGap(rows).time)
        assertEquals(1440,rows.last().minutes())
        assertEquals("01:00",nearestPair(rows,180f).time)
        assertEquals("24:00",nearestPair(rows,1439f).time)
    }
    @Test fun compareExport() {
        val a=example()
        val b=a.copy(day=a.day.minusDays(1))
        val csv=comparisonCsv(a,b,listOf(Difference("10:00",1000.0,1002.0)))
        assertTrue(csv.startsWith("\uFEFF日付A,日付B"))
        assertTrue(csv.contains("2026-01-02,2026-01-01,10:00,35.000000,139.000000,100.00,1000.000,1002.000,-2.000"))
        assertTrue(csv.endsWith("\r\n"))
    }
    private fun example():SavedDay {
        val row=Reading("10:00",1000.2,1012.0,15.0,1,15.5,"最寄り1局",listOf(Source("東京",3.0,1012.0)))
        return SavedDay(java.time.LocalDate.of(2026,1,2),Point(35.0,139.0),
            Report(100.0,"東京",listOf(row,row.copy(time="11:00",gradient=0.02 to -0.03)),true,0.0),60,"100")
    }
    @Test fun archiveRoundTrip() {
        val a=example()
        assertEquals(a,SavedDay.decode(org.json.JSONObject(a.encode().toString())))
    }
    @Test fun onlyMatchingTimes() {
        val a=example()
        val b=a.copy(day=a.day.minusDays(1),report=a.report.copy(rows=listOf(a.report.rows.first().copy(local=998.2))))
        val r=differences(a,b).single()
        assertEquals("10:00",r.time)
        assertEquals(2.0,r.delta,0.0001)
    }
    @Test(expected=IllegalArgumentException::class) fun rejectDifferentLocation() {
        val a=example()
        differences(a,a.copy(day=a.day.minusDays(1),point=Point(36.0,139.0)))
    }
    @Test fun timeSelection() {
        val a=Reading("21:00",1001.0,1010.0,10.0,1,11.0)
        val b=a.copy(time="24:00",local=1003.5)
        val rows=listOf(a,b)
        assertEquals(b,nearest(rows,1439f))
        assertEquals(2.5,deltaAt(rows,b,3)!!,0.001)
        assertNull(deltaAt(rows,b,1))
    }

    @Test fun stationMapping() {
        val values=doubleArrayOf(998.0,1010.0,12.0,2.0,13.0,1.0,0.0,0.0,
            1.0,2.2,1010.1,0.0,7.8,1009.7)
        val r=decodeReading("10:00",values,listOf("千葉","東京"))
        assertEquals("東京",r.sources.first().name)
        assertEquals("逆距離加重",r.method)
        assertNull(r.gradient)
        assertTrue(table(java.time.LocalDate.of(2026,1,1),Point(35.0,139.0),0.0,
            Report(3.0,"予備局",listOf(r),false,0.0),true).contains("東京・千葉,逆距離加重"))
    }
    @Test fun exportFormat() {
        val r=Report(3.6,"東京,横浜",listOf(Reading("24:00",1000.0,1001.0,10.0,2,10.1)),false,5.0)
        fun export(csv:Boolean)=table(java.time.LocalDate.of(2026,1,1),Point(35.0,139.0),5.0,r,csv)
        assertTrue(export(true).startsWith("\uFEFF日付,"))
        assertTrue(export(true).contains("3.60,5.00,8.60,1000.00,1001.00,-1.00"))
        assertTrue(export(true).contains("\"東京,横浜\""))
        assertTrue(export(false).contains("\r\n2026-01-01\t24:00\t"))
    }

    @Test fun oldPlaces() {
        assertEquals(0,place(true).length())
        assertEquals("自宅",place("""{"name":"自宅"}""").getString("name"))
    }
    @Test fun pressureChanges() {
        assertNull(change(1012.99,1010.0,3))
        assertNull(change(Double.NaN,1010.0,3))
        assertEquals("3時間で +3.0 hPa",change(1013.0,1010.0,3))
        assertEquals("3時間で -4.0 hPa",change(1006.0,1010.0,3))
    }
    @Test fun archive() {
        fun row(h:Int, sea:String) = "<tr><td>$h</td><td>1025.3</td><td>$sea</td><td>0.5</td><td>5.0</td></tr>"
        assertEquals(mapOf("01:00" to Observation(1028.3,5.0,1025.3,null),
            "02:00" to Observation(null,5.0,1025.3,null), "24:00" to Observation(1020.0,5.0,1025.3,null)),
            hourly(row(1,"1028.3")+row(2,"///")+row(24,"1020.0")))
    }

    @Test fun stationHistoryUsesObservationTimeAndNextDayFor24() {
        val day=java.time.LocalDate.of(2014,12,2)
        val slots=observationSlots(day,null)
        assertEquals(ObservationSlot("09:00",day,900),slots[8])
        assertEquals(ObservationSlot("10:00",day,1000),slots[9])
        assertEquals(ObservationSlot("24:00",day.plusDays(1),0),slots.last())
        val latest=java.time.OffsetDateTime.parse("2014-12-01T15:20:00Z")
        assertEquals(ObservationSlot("00:20",day,20),observationSlots(day,latest).last())
    }

    @Test fun validationRetainsActualPressureWithMissingInterpolationFields() {
        val raw=realtime("""{"20260101120000":{"normalPressure":[null,0],"pressure":[985.2,0]}}""")
        assertEquals(Observation(null,null,985.2,null),raw["12:00"])
    }

    @Test fun validationSummariesUseSignedErrorsAndGaugeAltitude() {
        val first=ValidationRow("01:00",1010.0,1012.0,10.0,22.0,listOf("横浜"),Point(35.0,139.0))
        val second=first.copy(time="02:00",estimated=1009.0,estimatedAltitude=4.0)
        val result=ValidationResult(listOf(first,second),24,false)
        assertEquals(0.5,result.meanError,1e-9)
        assertEquals(1.5,result.meanAbsoluteError,1e-9)
        assertEquals(kotlin.math.sqrt(2.5),result.rootMeanSquareError,1e-9)
        assertEquals(9.0,result.altitudeAbsoluteError,1e-9)
    }

    @Test fun amedas() {
        val result=realtime("""{
            "20250101001000":{"normalPressure":[1010.1,0],"temp":[-2.3,0]},
            "20250101002000":{"normalPressure":[1000,8],"temp":[0,0]},
            "20250101003000":{"normalPressure":[null,0],"temp":[0,0]}
        }""")
        assertEquals(mapOf("00:10" to Observation(1010.1,-2.3,null,null)), result)
    }
    @Test fun measuredFields() {
        val html="<tr>"+listOf("1","1025.3","1028.3","0.5","5.0","4.0","8.1","93").joinToString("") { "<td>$it</td>" }+"</tr>"
        assertEquals(Observation(1028.3,5.0,1025.3,93.0),hourly(html)["01:00"])
        val json="""{"20260101120000":{"normalPressure":[1010,0],"temp":[2,0],"pressure":[1008,8],"humidity":[0,0]}}"""
        assertEquals(Observation(1010.0,2.0,null,0.0),realtime(json)["12:00"])
    }
    @Test fun stationDetailsInBackupAndCsv() {
        val a=example()
        val s=Source("東京",1.2,1012.0,1009.0,11.1,65.0)
        val row=a.report.rows.first().copy(sources=listOf(s))
        val saved=a.copy(report=a.report.copy(rows=listOf(row)))
        val decoded=decodeBackup(Backup(emptyMap(),listOf(saved)).encode()).reports.single()
        assertEquals(s,decoded.report.rows.first().closest())
        assertTrue(table(a.day,a.point,0.0,saved.report,true).contains("東京,1.20,1009.00,1012.00,11.10,65,"))
    }
    @Test fun oldSourceWithoutMeasuredFields() {
        val json=example().encode()
        json.getJSONArray("rows").getJSONArray(0).getJSONArray(7).put(0,org.json.JSONArray("""["東京",3.0,1012.0]"""))
        val s=SavedDay.decode(json).report.rows.first().closest()!!
        assertNull(s.pressure)
        assertNull(s.humidity)
        assertEquals(1012.0,s.sea,0.001)
    }
    @Test fun csvCellEscapesAndProtectsFormulasWhileKeepingNumbers() {
        assertEquals("-2.500", csvCell("-2.500"))
        assertEquals("+1.20", csvCell("+1.20"))
        assertEquals("'=SUM(A1)", csvCell("=SUM(A1)"))
        assertEquals("'+cmd", csvCell("+cmd"))
        assertEquals("'@foo", csvCell("@foo"))
        assertEquals("'-foo", csvCell("-foo"))
        assertEquals("\"a,b\"\"c\"", csvCell("a,b\"c"))
        assertEquals("\"'=1,2\"", csvCell("=1,2"))
    }
    @Test fun allCsvExportersKeepSeparateCoordinateColumns() {
        val a=example()
        val b=a.copy(day=a.day.minusDays(1))
        val daily=dailySummaries(listOf(a),null,Metric.PRESSURE,false)
        val dailyLine=dailyCsv(listOf(a),daily,null,Metric.PRESSURE,false).trim().lines().last()
        assertEquals(dailyCsv(listOf(a),daily,null,Metric.PRESSURE,false).trim().lines().first().removePrefix("\uFEFF").split(",").size,
            dailyLine.split(",").size)
        assertFalse(dailyLine.contains("\"35.000000,139.000000"))

        val series=timeline(daily)
        val seriesLines=timelineCsv(listOf(a),series,null,Metric.PRESSURE).trim().lines()
        assertEquals(seriesLines.first().removePrefix("\uFEFF").split(",").size, seriesLines.last().split(",").size)

        val compLines=comparisonCsv(a,b,listOf(Difference("10:00",1000.0,1002.0))).trim().lines()
        assertEquals(compLines.first().removePrefix("\uFEFF").split(",").size, compLines.last().split(",").size)

        val window=ChangeWindow(
            Sample(a.day.atTime(9,0),1000.0,60),
            Sample(a.day.atTime(10,0),1002.5,60)
        )
        val changeLines=changesCsv(listOf(a),listOf(window),null,Metric.PRESSURE,1).trim().lines()
        assertEquals(changeLines.first().removePrefix("\uFEFF").split(",").size, changeLines.last().split(",").size)

        val badSite="=東京,局"
        assertTrue(comparisonCsv(a,b,listOf(Difference("10:00",1000.0,1002.0)),badSite,Metric.PRESSURE).contains("\"'=東京,局\""))
        assertTrue(dailyCsv(listOf(a),daily,badSite,Metric.PRESSURE,false).contains("\"'=東京,局\""))
        assertTrue(timelineCsv(listOf(a),series,badSite,Metric.PRESSURE).contains("\"'=東京,局\""))
        assertTrue(changesCsv(listOf(a),listOf(window),badSite,Metric.PRESSURE,1).contains("\"'=東京,局\""))
    }
    @Test fun placeLimitAllowsUpdatesButNotNewPlacesAtCapacity() {
        val full=(1..500).map { it.toString() }.toSet()
        assertTrue(placesFit(full,setOf("500")))
        assertFalse(placesFit(full,setOf("501")))
    }
    @Test fun restoreCountsOnlyNewPlacesAgainstLimit() {
        val saved=(1..499).map { it.toString() }.toSet()
        assertTrue(placesFit(saved,setOf("499","500")))
        assertFalse(placesFit(saved,setOf("499","500","501")))
    }
    @Test fun backupAccepts500PlacesAndRejects501() {
        val entry="""{"name":"地点","height":"0","manual":"","query":"","zoom":14,"layer":"std"}"""
        val places=(0..500).associate { i ->
            String.format(java.util.Locale.US,"%.6f,139.000000",35.0+i*0.001) to entry
        }
        val full=Backup(places.entries.take(500).associate { it.toPair() },emptyList())
        assertEquals(500,decodeBackup(full.encode()).places.size)
        assertThrows(IllegalArgumentException::class.java) { decodeBackup(Backup(places,emptyList()).encode()) }
    }
    @Test(expected=IllegalArgumentException::class) fun backupRejectsNonNumericManualElevation() {
        val entry="""{"name":"地点","height":"0","manual":"abc","query":"","zoom":14,"layer":"std"}"""
        decodeBackup(Backup(mapOf("35.000000,139.000000" to entry),emptyList()).encode())
    }
    @Test fun backupAllowsLongJoinedStationNamesWhileBoundingEachStation() {
        val base=example()
        val longNames="東京・".repeat(45)+"横浜"
        assertTrue(longNames.length in 121..512)
        val ok=base.copy(report=base.report.copy(names=longNames))
        assertEquals(longNames,decodeBackup(Backup(emptyMap(),listOf(ok)).encode()).reports.single().report.names)

        val badSource=Source("あ".repeat(121),1.0,1012.0)
        val bad=base.copy(report=base.report.copy(rows=listOf(base.report.rows.first().copy(sources=listOf(badSource)))))
        val rejected=try { decodeBackup(Backup(emptyMap(),listOf(bad)).encode()); false }
        catch(_:IllegalArgumentException) { true }
        assertTrue(rejected)
    }
}

// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs.report
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipInputStream

data class Draft(val date: String, val login: String?, val arrival: String?, val pickup: String?, val delivery: String?, val destination: String?, val logoff: String?, val warnings: List<String>, val carryOver: CarryOverPickup? = null, val driver: String? = null, val driverConflict: Boolean = false) {
 fun forTodayDemo(): Draft = carryOver?.let { copy(arrival=it.time,pickup=it.location,carryOver=null,
  warnings=warnings.map{ note -> note.replace("First Arrival left UNKNOWN unless you explicitly use the approximate time.",
   "Demo uses this earlier time for First Arrival.") }) } ?: this
 fun demoText(signature: String, odometerKm: String): String =
  render(signature, false, "Odometer: ${requireNotNull(ReportUiPolicy.odometerKm(odometerKm))} km\n")
 fun demoPreview(odometerKm: String): String =
  if (ReportUiPolicy.odometerKm(odometerKm) == null) render("[SIGNATURE]", false, "Odometer: [REQUIRED]\n")
  else demoText("[SIGNATURE]", odometerKm)
 fun text(signature: String, useApproximatePickup: Boolean = false): String =
  render(signature, useApproximatePickup, "")
 private fun render(signature: String, useApproximatePickup: Boolean, odometerLine: String): String {
  require(signature.isNotBlank() && signature.length<=120 && !UNSAFE.containsMatchIn(signature))
  val chosenTime=if(useApproximatePickup)carryOver?.time?.let{"~"+it} else null
  val chosenSite=if(useApproximatePickup)carryOver?.location else null
  fun endpoint(time:String?,site:String?):String=(time?:"UNKNOWN")+(site?.takeIf{it.isNotBlank()}?.let{" $it"}?:"")
  return "Date: $date\nLogin: ${login ?: "UNKNOWN"}\nFirst Arrival: ${endpoint(chosenTime ?: arrival,chosenSite ?: pickup)}\nLast Delivery: ${endpoint(delivery,destination)}\nLogoff: ${logoff ?: "UNKNOWN"}\n$odometerLine${signature.trim()}\n"
 }
}
data class CarryOverPickup(val time:String,val location:String,val jobId:String)
val UNSAFE=Regex("[\\p{Cntrl}\\p{Cf}\\p{Zl}\\p{Zp}]")
object ReportUiPolicy {
 fun today(clock:java.time.Clock=java.time.Clock.systemDefaultZone()):LocalDate=LocalDate.now(clock)
 fun rememberedSignature(value:String):String?=if(value.length<=120&&!UNSAFE.containsMatchIn(value))value.trim() else null
 fun odometerKm(value:String):Long? = value.trim().takeIf { it.matches(Regex("[0-9]{1,9}")) }?.toLong()
 fun suburb(value:String):String=value.replace(Regex("(?i) (?=[0-9]{4} (?:NSW|VIC|QLD|SA|WA|TAS|NT|ACT)$)[0-9]{4} (?:NSW|VIC|QLD|SA|WA|TAS|NT|ACT)$"),"")
}
class ImportProblem(val code:String):Exception(code)
private fun bound(ok:Boolean,code:String){if(!ok)throw ImportProblem(code)}
enum class TimestampShape { SENTINEL, CANONICAL_INVALID, DATE_ONLY, TIME_ONLY, ISO_T_STYLE, SLASH_DATE_STYLE, CANONICAL_WITH_SUFFIX, ENCODED_TEXT, OTHER }
object TimestampShapes {
 private val canonical=Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")
 private val date=Regex("\\d{4}-\\d{2}-\\d{2}")
 private val time=Regex("\\d{2}:\\d{2}(?::\\d{2})?")
 private val iso=Regex("\\d{4}-\\d{2}-\\d{2}T.*")
 private val slash=Regex("\\d{1,4}/\\d{1,2}/\\d{1,4}.*")
 fun classify(s:String):TimestampShape=when{
  s.lowercase(java.util.Locale.ROOT) in setOf("null","none","n/a","-","0")->TimestampShape.SENTINEL
  canonical.matches(s)->TimestampShape.CANONICAL_INVALID
  date.matches(s)->TimestampShape.DATE_ONLY
  time.matches(s)->TimestampShape.TIME_ONLY
  iso.matches(s)->TimestampShape.ISO_T_STYLE
  slash.matches(s)->TimestampShape.SLASH_DATE_STYLE
  s.length>19&&canonical.matches(s.take(19))->TimestampShape.CANONICAL_WITH_SUFFIX
  s.contains("&#")||s.contains("&quot;")||s.contains("&nbsp;")->TimestampShape.ENCODED_TEXT
  else->TimestampShape.OTHER
 }
}
private data class Record(val fields:Map<String,String>, val conflict:Boolean, val source:String,val headerDate:String?)
object Extractor {
 private val driverPattern=Regex("""(?:^|[>\r\n])\h*Driver\h+No\h*:\h*([0-9]{1,8})(?=\h|[<\r\n]|$)""",RegexOption.IGNORE_CASE)
 private val keys=setOf("MsgType","Date","Time","JobID","LegId","LegID","FrLegId","ToLegId","FrCoy","FrLoc","ToCoy","ToLoc","Status","TimePU","TimeDel","FrArrTime","ToArrTime","ArriveDate","ArriveTime")
 private val pickupScreen=Regex("""com\.sicab\.cisdriver3\.activity\.JobPickupActivity - loadData\(\) \(jobId: ([0-9]{1,10}), lineNo: 1\)""")
 private val fieldKey=Regex("\\b([A-Za-z]+)=")
 private fun starts(s:String, budget:()->Unit)=sequence<Int>{
  var atStart=true
  for(i in s.indices){
   if(i%8192==0)budget()
   if(atStart && i+25<=s.length){
    var valid=true
    for(j in 0 until 25){
     val expected=when(j){4,7->'-';10,24->' ';13,16,23->':';19->'.';else->null}
     if(if(expected!=null)s[i+j]!=expected else s[i+j] !in '0'..'9'){valid=false;break}
    }
    if(valid)yield(i)
   }
   atStart=s[i]=='\n'||s[i]=='\r'||s[i]=='\u0085'||s[i]=='\u2028'||s[i]=='\u2029'
  }
 }

 fun read(input:InputStream, today:LocalDate, cancelled:()->Boolean = {false}):Draft {
  val pickupScreens=mutableMapOf<String,String>(); val records=mutableListOf<Record>();val compatible=mutableListOf<Record>(); val logins=mutableSetOf<String>(); val drivers=mutableSetOf<String>(); var total=0;var entries=0;var frames=0;var lines=0;var infoEntries=0;var loginMarkers=0;var loginParsed=0;var loginOtherDay=0;val started=System.nanoTime()
  fun budget(){bound(!cancelled() && !Thread.currentThread().isInterrupted,"CANCELLED");bound(System.nanoTime()-started<=10_000_000_000L,"TIME_LIMIT")}
  ZipInputStream(input).use { z ->
   while(true){budget();val entry=z.nextEntry ?: break;bound(++entries<=1000,"ENTRY_LIMIT");val out=java.io.ByteArrayOutputStream();val buf=ByteArray(8192)
    while(true){budget();val n=z.read(buf);if(n<0)break;total+=n;bound(total<=32*1024*1024,"EXPANDED_BYTES_LIMIT");out.write(buf,0,n)}
    budget();val s=out.toString("UTF-8");budget()
    if(entry.name == "sys-info.html" || entry.name.endsWith("/sys-info.html")) {
     infoEntries++; loginMarkers+=Regex("Logged in:").findAll(s).count()
     if(out.size()<=32768) driverPattern.findAll(s).forEach { drivers.add(it.groupValues[1]) }
    }
    if(entry.name.endsWith("sys-info.html")) Regex("Logged in: (?:true|false) (\\d{2}/\\d{2}/\\d{4}) (\\d{2}:\\d{2}):\\d{2}").findAll(s).forEach { m ->
     try{val d=LocalDate.parse(m.groupValues[1],DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(java.time.format.ResolverStyle.STRICT));val t=LocalTime.parse(m.groupValues[2]);loginParsed++;if(d==today)logins.add(t.format(DateTimeFormatter.ofPattern("HHmm"))) else loginOtherDay++}catch(_:Exception){} }
    if(!entry.name.endsWith(".txt")&&!entry.name.endsWith(".log"))continue
    val matches=starts(s,::budget).iterator();var current=if(matches.hasNext())matches.next() else null;while(current!=null){budget();frames++;val next=if(matches.hasNext())matches.next() else null;val block=s.substring(current+25,next ?: s.length);val headerClock=s.substring(current+11,current+19);val headerDate=s.substring(current,current+10).takeIf{runCatching{LocalDate.parse(it);LocalTime.parse(headerClock);true}.getOrDefault(false)}
     if(entry.name in setOf("debug/log.txt","debug/log.back.txt") && s.regionMatches(current,today.toString(),0,10)){
      val t=s.substring(current+11,current+19)
      val id=pickupScreen.matchEntire(block.trimEnd('\r','\n'))?.groupValues?.get(1)
      if(id!=null&&validTime(t)&& (pickupScreens[id]==null||t<pickupScreens.getValue(id))){
       bound(pickupScreens.containsKey(id)||pickupScreens.size<1000,"DAY_EVENT_LIMIT")
       pickupScreens[id]=t
      }
     }
     current=next;bound(block.length<=65536,"RECORD_LENGTH_LIMIT")
     if(block.length<=256 && !block.contains('=') && !block.trimStart().startsWith("{"))continue
     val alternative=CompatEvidence.parse(block,keys,::budget)
     alternative?.let{(fields,conflict)->bound(compatible.size<5000,"COMPAT_RECORD_LIMIT");compatible.add(Record(fields,conflict,if(block.trim().startsWith("{"))"flat-json-unverified" else "case-text-unverified",headerDate))}
     if(block.trim().startsWith("{"))continue
     if(!block.contains("MsgType="))continue
     val f=mutableMapOf<String,String>();var conflict=alternative?.second==true
     for(line in block.lineSequence()){budget();bound(++lines<=100000,"LINE_LIMIT");val match=fieldKey.find(line.take(200)) ?: continue;val k=match.groupValues[1];val v=line.substring(match.range.last+1);if(k.equals("SanitizationConflict",ignoreCase=true)&&v.trim()=="1"){conflict=true;continue};if(k !in keys)continue;bound(v.length<=160,"FIELD_LENGTH_LIMIT");if(k in f)conflict=true else f[k]=UNSAFE.replace(v," ").trim()}
     if(f["LegId"]!=null&&f["LegID"]!=null&&f["LegId"]!=f["LegID"])conflict=true
     bound(records.size<5000,"CANDIDATE_RECORD_LIMIT");records.add(Record(f,conflict,if(block.startsWith("Sending: "))"send-looking" else "other",headerDate))
    }
   }
  }
  budget();bound(entries>0,"EMPTY_ARCHIVE")
  val warnings=mutableListOf("UNVERIFIED lexical candidates: free text can imitate records; not a verified timesheet.","Retained earliest/latest entries may not be complete shift endpoints. Device-local date/time; timezone not supplied.")
  warnings.add("Structural diagnostics: sys_info_entries=$infoEntries, login_labels=$loginMarkers, parsed_login_snapshots=$loginParsed, other_date_login_snapshots=$loginOtherDay, framed_blocks=$frames. Counts only; not report values.")
  for(type in listOf("Arrive","D","Logoff")){
   val rs=records.filter{it.fields["MsgType"]==type}
   val selected=rs.filter{it.fields["Date"]==today.toString()}
   warnings.add("Structural $type: recognized=${rs.size}, selected_date=${selected.size}, selected_date_valid_time=${selected.count{validTime(it.fields["Time"])}}, conflicting=${rs.count{it.conflict}}. No raw values retained by diagnostics.")
  }
  val snapshotGroups=mutableMapOf<List<String>,MutableList<Pair<String,Record>>>()
  for(r in records+compatible){
   budget()
   if(r.fields["MsgType"]!="J")continue
   val job=r.fields["JobID"]?.takeIf{it.isNotBlank()} ?: continue
   for(field in listOf("TimePU","TimeDel","FrArrTime","ToArrTime")){
    val value=r.fields[field] ?: continue
    val leg=r.fields[if(field=="TimePU"||field=="FrArrTime")"FrLegId" else "ToLegId"]?.takeIf{it.isNotBlank()} ?: continue
    snapshotGroups.getOrPut(listOf(job,leg,field)){mutableListOf()}.add(value to r)
   }
  }
  var conflictingSnapshots=0;var malformedSnapshots=0;var emptySnapshots=0;var otherDaySnapshots=0;var jobDateMismatch=0;val snapshotHints=mutableListOf<String>();val unsupportedShapes=mutableMapOf<TimestampShape,Int>();val otherStructures=mutableMapOf<String,Int>()
  for((key,observations)in snapshotGroups){
   budget()
   if(observations.any{it.second.conflict}||observations.map{it.first}.distinct().size!=1){conflictingSnapshots++;continue}
   val value=observations.first().first
   if(value.isBlank()){emptySnapshots++;continue}
   val dt=try{java.time.LocalDateTime.parse(value,DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(java.time.format.ResolverStyle.STRICT))}catch(_:Exception){malformedSnapshots++;null}
   if(dt==null){val shape=TimestampShapes.classify(value);unsupportedShapes[shape]=(unsupportedShapes[shape]?:0)+1
    if(shape==TimestampShape.OTHER){
     val category=when{
      Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}").matches(value)->"DATE_MINUTE"
      value.all{it in '0'..'9'}->"DIGITS_ONLY"
      value.startsWith("<")&&value.endsWith(">")->"ANGLE_WRAPPED"
      value.startsWith("\"")&&value.endsWith("\"")->"QUOTED"
      value.any{it.isDigit()}->"MIXED_WITH_DIGITS"
      else->"NO_DIGITS"
     };otherStructures[category]=(otherStructures[category]?:0)+1
    };continue}
   if(dt.toLocalDate()!=today){otherDaySnapshots++;continue}
   if(observations.any{it.second.fields["Date"]!=null&&it.second.fields["Date"]!=today.toString()})jobDateMismatch++
   val sources=observations.map{it.second.source}.distinct().sorted().joinToString("/")
   snapshotHints.add(key[2]+" "+dt.format(DateTimeFormatter.ofPattern("HHmm"))+" ["+sources+"]")
  }
  if(snapshotHints.isNotEmpty())warnings.add("UNVERIFIED job-snapshot alternatives (not report values): "+snapshotHints.distinct().sorted().take(10).joinToString("; ")+(if(snapshotHints.distinct().size>10)" (more omitted)" else "")+". TimePU=pickup action, TimeDel=delivery action, FrArrTime/ToArrTime=arrival/wait fields. Source labels classify log prefixes only, not sender authenticity. Freshness and complete shift coverage UNKNOWN; these may be stale/replayed job updates, not confirmed endpoints. No automatic selection.")
  if(emptySnapshots>0)warnings.add("Blank job-snapshot timestamp groups (archive-wide): "+emptySnapshots+". Missing placeholders, not malformed event times.")
  if(otherDaySnapshots>0)warnings.add("Valid job-snapshot timestamp groups outside selected event date: "+otherDaySnapshots+". Not used for this report.")
  if(jobDateMismatch>0)warnings.add("Selected-event-date snapshot groups with a different/unrecognized job Date field: "+jobDateMismatch+". Job scheduling date is not action date; no date substitution performed.")
  if(conflictingSnapshots>0)warnings.add("Conflicting job-snapshot field groups excluded (archive-wide): "+conflictingSnapshots+". No newest-value guess.")
  if(malformedSnapshots>0)warnings.add("Nonempty invalid/unsupported job-snapshot timestamp groups excluded (archive-wide): "+malformedSnapshots+".")
  if(unsupportedShapes.isNotEmpty())warnings.add("Unsupported timestamp shapes (archive-wide; labels only, no inferred values): "+unsupportedShapes.toSortedMap(compareBy{it.name}).entries.joinToString(", "){it.key.name+"="+it.value}+". Shape is not semantic validation; no format conversion or date guessing performed.")
  if(otherStructures.isNotEmpty())warnings.add("OTHER structure counts: "+otherStructures.toSortedMap().entries.joinToString(", "){it.key+"="+it.value}+". Shape only, not decoded or inferred times.")
  val paired=records.filter{it.fields["MsgType"] in setOf("P","D") && !it.fields["JobID"].isNullOrBlank() && !(it.fields["LegId"]?:it.fields["LegID"]).isNullOrBlank() && (it.fields.containsKey("ArriveDate")||it.fields.containsKey("ArriveTime"))}
  val arrivalGroups=paired.groupBy{listOf(it.fields["JobID"],it.fields["LegId"]?:it.fields["LegID"],it.fields["MsgType"])}
  val arrivalHints=mutableListOf<String>();var arrivalConflict=0;var arrivalMissing=0;var arrivalInvalid=0
  for((_,rs)in arrivalGroups){
   budget()
   val pairs=rs.map{it.fields["ArriveDate"] to it.fields["ArriveTime"]}.distinct()
   if(rs.any{it.conflict}||pairs.size!=1){arrivalConflict++;continue}
   val (date,time)=pairs.single()
   if(date.isNullOrBlank()||time.isNullOrBlank()){arrivalMissing++;continue}
   val dt=try{java.time.LocalDateTime.parse(date+" "+time,DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(java.time.format.ResolverStyle.STRICT))}catch(_:Exception){arrivalInvalid++;null}
   if(dt==null||dt.toLocalDate()!=today)continue
   arrivalHints.add(rs.first().fields["MsgType"]+" arrival "+dt.format(DateTimeFormatter.ofPattern("HHmm"))+" ["+rs.map{it.source}.distinct().sorted().joinToString("/")+"]")
  }
  if(arrivalHints.isNotEmpty())warnings.add("UNVERIFIED paired ArriveDate+ArriveTime alternatives from P/D action-message text: "+arrivalHints.distinct().sorted().take(10).joinToString("; ")+(if(arrivalHints.distinct().size>10)" (more omitted)" else "")+". These map to stored leg wait/arrival time, not send time or confirmed shift endpoints. Prefix provenance is unauthenticated; freshness and completeness UNKNOWN. Evidence only; no report autofill.")
  if(arrivalConflict+arrivalMissing+arrivalInvalid>0)warnings.add("Paired-arrival exclusions (archive-wide): conflicting="+arrivalConflict+", missing_pair="+arrivalMissing+", invalid_pair="+arrivalInvalid+". No fallback to message Date or time-only fields.")
  val events=records.filter { r -> r.fields["Date"]==today.toString() && r.fields["MsgType"] in setOf("Arrive","D","Logoff") && validTime(r.fields["Time"]) };bound(events.size<=200,"DAY_EVENT_LIMIT")
  val headerMismatch=events.count{it.headerDate!=today.toString()}
  if(headerMismatch>0)warnings.add("Selected-date explicit action records with different or invalid log-header date: $headerMismatch. Their own action date/time is used only as unverified evidence, never substituted from the header.")
  val grouped=events.groupBy { listOf(it.fields["MsgType"],it.fields["JobID"],it.fields["LegId"]?:it.fields["LegID"],it.fields["Time"]) }
  fun identicalAction(rs:List<Record>):Boolean {val f=rs.first().fields;return f["MsgType"] in setOf("Arrive","D")&&!f["JobID"].isNullOrBlank()&&!(f["LegId"]?:f["LegID"]).isNullOrBlank()&&rs.none{it.conflict}&&rs.map{it.fields}.distinct().size==1}
  val mixedSource=grouped.values.filter { rs -> !rs.any{it.conflict} && rs.map{it.fields}.distinct().size==1 && rs.map{it.source}.distinct().size>1 }
  for(type in listOf("Arrive","D","Logoff")){
   val dedup=mixedSource.filter{it.first().fields["MsgType"]==type&&identicalAction(it)}
   if(dedup.isNotEmpty())warnings.add("$type identical action copies deduplicated across log prefixes: ${dedup.size} groups. Recognized identity/time/fields agree; provenance remains unauthenticated and report UNVERIFIED. Not independent confirmation or complete-shift proof.")
   val hints=mixedSource.filter{it.first().fields["MsgType"]==type&&!identicalAction(it)}.mapNotNull{minute(it.first().fields["Time"])}.distinct().sorted()
   if(hints.isNotEmpty())warnings.add("$type excluded mixed-source lexical times: "+hints.take(10).joinToString(", ")+(if(hints.size>10)" (more omitted)" else "")+". These are NOT confirmed events or shift endpoints; identical text appears under different log prefixes. Main report stays UNKNOWN unless other nonconflicting evidence exists.")
   if(events.none{it.fields["MsgType"]==type})warnings.add("$type: no selected-date, valid-time lexical record recognized. This does not establish that the event did not occur; retained logs, format support and rotation may limit coverage.")
  }
  if(logins.isEmpty())warnings.add("No selected-date login snapshot. sys-info is generated at export and reflects latest login state, not a historical login ledger.")
  if(logins.size>1)warnings.add("Multiple selected-date login snapshot times disagree; login excluded.")
  val clean=grouped.values.filter { rs -> !rs.any{it.conflict} && rs.map{it.fields}.distinct().size==1 && (rs.map{it.source}.distinct().size==1||identicalAction(rs)) }.map{it.first()}
  if(clean.size!=grouped.size)warnings.add("Conflicting candidate records excluded; coverage incomplete.")
  val arrival=clean.filter{it.fields["MsgType"]=="Arrive"}.minByOrNull{it.fields["Time"]!!};val delivery=clean.filter{it.fields["MsgType"]=="D"}.maxByOrNull{it.fields["Time"]!!}
  fun location(event:Record?):String? {if(event==null)return null;val id=event.fields["JobID"]?:return null;val leg=event.fields["LegId"]?:event.fields["LegID"]?:return null
   val matches=records.filter{!it.conflict&&it.fields["MsgType"]=="J"&&it.fields["JobID"]==id}.flatMap{r -> listOf("Fr","To").filter{dir -> numericLeg(r.fields[dir+"LegId"])!=null&&numericLeg(r.fields[dir+"LegId"])==numericLeg(leg)&&(event.fields["MsgType"]!="D"||dir=="To")}.mapNotNull{dir -> val company=r.fields[dir+"Coy"];val suburb=r.fields[dir+"Loc"];if(company.isNullOrBlank()||suburb.isNullOrBlank())null else company to suburb}}.distinct()
   return matches.singleOrNull()?.let{(company,suburb)->if(company.matches(Regex("SITE-[0-9]+"))||suburb.matches(Regex("SITE-[0-9]+"))) null else EndpointLabels.site(company,suburb)}
  }
  val recordedMinute=minute(arrival?.fields?.get("Time"))
  val dayJobs=records.filter{it.fields["MsgType"]=="J"&&it.fields["JobID"] in pickupScreens}.groupBy{it.fields["JobID"]}
  val olderScreens=pickupScreens.mapNotNull{(id,t)->
   budget()
   val candidates=dayJobs[id].orEmpty()
   val context=candidates.map{Triple(it.fields["Date"],it.fields["FrCoy"],it.fields["FrLoc"])}.distinct().singleOrNull() ?: return@mapNotNull null
   if(candidates.any{it.conflict})return@mapNotNull null
   val scheduled=try{LocalDate.parse(context.first)}catch(_:Exception){return@mapNotNull null}
   if(scheduled>=today || context.second.isNullOrBlank() || context.third.isNullOrBlank())return@mapNotNull null
   val clock=minute(t) ?: return@mapNotNull null
   if(recordedMinute!=null&&clock>=recordedMinute)return@mapNotNull null
   CarryOverPickup(clock,"",id)
  }
  val firstOlder=olderScreens.minOfOrNull{it.time}
  val carryOver=olderScreens.filter{it.time==firstOlder}.singleOrNull()
  if(firstOlder!=null)warnings.add(if(carryOver==null)"Multiple earlier carry-over pickups match the same minute. First Arrival left UNKNOWN." else "Earlier carry-over: ${carryOver.time} (job ${carryOver.jobId}). The pickup screen opened on the report date, but the job is dated earlier. This is not an arrival scan. First Arrival left UNKNOWN unless you explicitly use the approximate time.")
  val logoffs=clean.filter{it.fields["MsgType"]=="Logoff"&&it.fields["Status"] in setOf("OK","SOK")}.map{minute(it.fields["Time"])}.distinct();if(logoffs.isNotEmpty())warnings.add("Logoff is response-text time, not verified state transition or authenticated server time.")
  budget();return Draft(today.format(DateTimeFormatter.BASIC_ISO_DATE),logins.singleOrNull(),recordedMinute.takeIf{firstOlder==null},location(arrival).takeIf{firstOlder==null},minute(delivery?.fields?.get("Time")),location(delivery),logoffs.singleOrNull(),warnings,carryOver,drivers.singleOrNull(),drivers.size>1)
 }
 private fun numericLeg(s:String?):Int?=s?.takeIf{it.isNotEmpty()&&it.length<=10&&it.all{c->c in '0'..'9'}}?.toIntOrNull()
 private fun validTime(s:String?)=try{s!=null&&Regex("\\d{2}:\\d{2}:\\d{2}").matches(s)&&LocalTime.parse(s)!=null}catch(_:Exception){false}
 private fun minute(s:String?)=s?.substring(0,5)?.replace(":","")
}

private object CompatEvidence {
 private val fieldKey=Regex("\\b([A-Za-z]+)=")
 fun parse(block:String,allowed:Set<String>,budget:()->Unit):Pair<Map<String,String>,Boolean>? {
  val names=allowed.associateBy{it.lowercase(java.util.Locale.ROOT)}
  val out=mutableMapOf<String,String>();var conflict=false;var changed=false
  fun put(k:String,v:String){if(k.equals("SanitizationConflict",ignoreCase=true)&&v.trim()=="1"){conflict=true;return};val name=names[k.lowercase(java.util.Locale.ROOT)]?:return
   if(name!=k||v.contains("<br/>"))changed=true
   if(v.length>160)throw ImportProblem("FIELD_LENGTH_LIMIT")
   if(name in out)conflict=true else out[name]=UNSAFE.replace(v.replace("<br/>","\n")," ").trim()
  }
  val s=block.trim()
  if(s.startsWith("{")){
   var i=0;var fields=0
   fun ws(){while(i<s.length&&s[i] in " \t\r\n")i++}
   fun take(c:Char){ws();require(i<s.length&&s[i++]==c)}
   fun str():String{
    ws();require(i<s.length&&s[i++]=='"');val b=StringBuilder()
    while(i<s.length){if(i%1024==0)budget();val c=s[i++];if(c=='"')return b.toString()
     require(c>='\u0020')
     if(c!='\\')b.append(c) else{
      require(i<s.length)
      when(val e=s[i++]){'"','\\','/'->b.append(e);'b'->b.append('\b');'f'->b.append('\u000c');'n'->b.append('\n');'r'->b.append('\r');'t'->b.append('\t')
       'u'->{require(i+4<=s.length);val h=s.substring(i,i+4);require(h.all{it in "0123456789abcdefABCDEF"});b.append(h.toInt(16).toChar());i+=4}
       else->error("Unsupported escape")}
     }
     require(b.length<=65536)
    };error("Unterminated string")
   }
   try{
    take('{');ws()
    if(i<s.length&&s[i]=='}')i++ else while(true){
     require(++fields<=256);val k=str();take(':');val v=str();put(k,v);ws()
     require(i<s.length);val c=s[i++];if(c=='}')break;require(c==',')
    }
    ws();require(i==s.length)
   }catch(e:ImportProblem){throw e}catch(_:Exception){throw ImportProblem("COMPAT_JSON_INVALID")}
  }else{
   var count=0
   for(line in block.lineSequence()){
    budget()
    if(++count>1000)throw ImportProblem("COMPAT_LINE_LIMIT")
    val m=fieldKey.find(line.take(200))?:continue
    put(m.groupValues[1],line.substring(m.range.last+1))
   }
  }
  return if((out["MsgType"]=="J"||conflict)&&(s.startsWith("{")||changed))out to conflict else null
 }
}

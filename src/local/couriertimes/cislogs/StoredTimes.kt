// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs

import java.io.IOException
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.zip.ZipInputStream
import local.couriertimes.cislogs.report.Extractor
import local.couriertimes.cislogs.report.EndpointLabels

internal object StoredTimes {
 enum class ShareStep { SHARE, NAME, ODOMETER }
 data class Summary(val times:String,val finished:Boolean) {
  val hasSignature:Boolean get()=finished&&times.lineSequence().any{
   it.isNotBlank()&&!it.startsWith("Date: ")&&!it.startsWith("Login: ")&&!it.startsWith("First Arrival: ")&&!it.startsWith("Last Delivery: ")&&!it.startsWith("Logoff: ")&&!it.startsWith("Odometer: ")
  }
  fun shareStep(signature:String,odometer:String,requireOdometer:Boolean):ShareStep {
   if(hasSignature)return ShareStep.SHARE
   if(signature.isBlank())return ShareStep.NAME
   val cachedOdometer=times.lineSequence().any{it.matches(Regex("Odometer: [0-9]{1,9} km"))}
   return if(requireOdometer&&odometer.isEmpty()&&!cachedOdometer)ShareStep.ODOMETER else ShareStep.SHARE
  }
  fun report(signature:String,odometer:String):String = if(hasSignature) withOdometer(times,odometer) else buildString{
   append(withOdometer(times,odometer))
   append(signature).append('\n')
  }
 }
 private const val LIMIT=33000
 private const val LEGACY="UNVERIFIED input-derived report. Check all fields before sharing.\n\n"

 @JvmStatic fun details(store:LogArchive,entry:LogArchive.Entry):String {
  val summary=load(store,entry)
  return buildString{
   val shown=withOdometer(summary.times,readOdometer(store,entry).orEmpty())
   append(shown.lineSequence().drop(1).joinToString("\n").trimEnd())
  }
 }

 @JvmStatic fun readOdometer(store:LogArchive,entry:LogArchive.Entry):String?=try{
  readOdometerForShare(store,entry)
 }catch(_:IOException){null}

 @Throws(IOException::class)
 fun readOdometerForShare(store:LogArchive,entry:LogArchive.Entry):String?=
  store.readSidecar(entry,"odometer")?.let{StoredReportSchema.odometer(it)}

 @JvmStatic @Throws(IOException::class)
 fun saveOdometer(store:LogArchive,entry:LogArchive.Entry,reading:String){
  if(!reading.matches(Regex("[0-9]{1,9}")))throw IOException("Invalid odometer")
  store.writeSidecar(entry,"odometer",reading.toByteArray(Charsets.UTF_8))
 }

 fun shareText(report:String):String =
  report.lineSequence().map{it.trimEnd()}.filter{it.isNotBlank()}.joinToString("\n",postfix="\n")

 private fun currentPolicy(store:LogArchive,entry:LogArchive.Entry):Boolean =
  store.readSidecar(entry,"privacy-policy")?.contentEquals(ProtectedLogRepository.privacyPolicy())==true

 private fun privateSafeSummary(store:LogArchive,entry:LogArchive.Entry,result:Summary):Summary {
  // Source-derived and imported cache strings never establish retained location labels.
  var text=FinishedReportSchema.withoutPrivateSuffixes(result.times,entry.date)
  if(currentPolicy(store,entry)){
   val labels=store.readSidecar(entry,"endpoint-labels")?.let{EndpointLabels.read(it)}?:listOf(null,null)
   text=text.lineSequence().filter{it.isNotBlank()}.joinToString("\n",postfix="\n"){line->
    val i=when{line.startsWith("First Arrival: ")->0;line.startsWith("Last Delivery: ")->1;else->-1}
    val label=labels.getOrNull(i)
    if(label!=null&&line.substringAfter(": ")==label.first)line+" "+label.second else line
   }
  }
  return result.copy(times=text)
 }

 private fun readCorrections(store:LogArchive,entry:LogArchive.Entry):Array<String?> {
  val result=arrayOfNulls<String>(TimeCorrections.LABELS.size)
  try {
   store.readSidecar(entry,"corrections")?.let{ bytes ->
    val rows=StoredReportSchema.corrections(bytes)
    if(!currentPolicy(store,entry))for(i in 1..2){
     val p=rows[i].indexOf(' ');if(p>=0)rows[i]=rows[i].substring(0,p)
    }
    for(i in result.indices)if(rows[i].isNotEmpty())result[i]=rows[i]
   }
  }catch(_:java.io.FileNotFoundException){}
  return result
 }

 @JvmStatic fun editableValues(store:LogArchive,entry:LogArchive.Entry):Array<String> =
  TimeCorrections.values(load(store,entry).times)

 @JvmStatic @Synchronized @Throws(IOException::class)
 fun saveCorrections(store:LogArchive,entry:LogArchive.Entry,values:Array<String>){
  store.writeSidecar(entry,"corrections",prepareCorrections(store,entry,values))
 }

 @JvmStatic @Synchronized @Throws(IOException::class)
 fun prepareCorrections(store:LogArchive,entry:LogArchive.Entry,values:Array<String>):ByteArray{
  val original=TimeCorrections.values(loadAuthoritative(store,entry){false}.times)
  try{originalSummary(store,entry){false}}catch(_:Exception){}
  val corrections=values.mapIndexed{i,value->
   val corrected=TimeCorrections.normalize(i,value)
   if(corrected==original[i]) "" else corrected
  }
  val bytes=corrections.joinToString("\n",postfix="\n").toByteArray(Charsets.UTF_8)
  StoredReportSchema.corrections(bytes)
  return bytes
 }

 @Synchronized fun load(store:LogArchive,entry:LogArchive.Entry,cancelled:()->Boolean={false}):Summary {
  if(cancelled())throw IOException("Cancelled")
  val summary=loadAuthoritative(store,entry,cancelled)
  if(cancelled())throw IOException("Cancelled")
  val corrections=readCorrections(store,entry)
  if(cancelled())throw IOException("Cancelled")
  return if(corrections.all{it==null}) summary
   else summary.copy(times=TimeCorrections.apply(summary.times,corrections))
 }

 private fun withOdometer(times:String,reading:String):String {
  if(reading.isEmpty())return times
  val rows=times.lineSequence().filter{it.isNotEmpty()&&!it.startsWith("Odometer: ")}.toMutableList()
  val logoff=rows.indexOfFirst{it.startsWith("Logoff: ")}
  if(logoff>=0)rows.add(logoff+1,"Odometer: $reading km")
  return rows.joinToString("\n",postfix="\n")
 }

 private fun loadAuthoritative(store:LogArchive,entry:LogArchive.Entry,cancelled:()->Boolean):Summary {
  try{
   store.readSidecar(entry,"times")?.let{
    val derived=store.readSidecar(entry,"times-derived")
    val oldDerived=!currentPolicy(store,entry)&&derived!=null&&java.security.MessageDigest.isEqual(
      derived,java.security.MessageDigest.getInstance("SHA-256").digest(it))
    if(!oldDerived){
     val cache=StoredReportSchema.cache(it,entry.driver,entry.date,false)
     return privateSafeSummary(store,entry,Summary(cache.text,cache.finished))
    }
   }
  }catch(_:IOException){}
  val result=sourceReport(store,entry,cancelled)
  if(cancelled())throw IOException("Cancelled")
  if(!currentPolicy(store,entry))return result
  try{
   val cache=StoredReportSchema.encode(FinishedReportSchema.withoutPrivateSuffixes(result.times,entry.date),entry.driver,entry.date,result.finished,false)
   val fields=linkedMapOf("times" to cache,"times-derived" to java.security.MessageDigest.getInstance("SHA-256").digest(cache))
   if(!result.finished)originalFields(store,entry,result,fields)
   if(cancelled())throw IOException("Cancelled")
   store.writeSidecars(entry,fields)
  }catch(_:IOException){}
  if(cancelled())throw IOException("Cancelled")
  return result
 }

 private fun originalFields(store:LogArchive,entry:LogArchive.Entry,result:Summary,fields:MutableMap<String,ByteArray>){
  if(result.finished)return
  val bytes=StoredReportSchema.encode(FinishedReportSchema.withoutPrivateSuffixes(result.times,entry.date),entry.driver,entry.date,false,true)
  if(store.readSidecar(entry,"original-report")==null)fields["original-report"]=bytes
  // Only source-derived data can populate this authenticated local verification
  // sidecar. Debug import/export strips it, so plaintext metadata cannot attest itself.
  fields["original-verified"]=bytes
 }

 private fun originalSummary(store:LogArchive,entry:LogArchive.Entry,cancelled:()->Boolean):Summary? {
  val restored=store.readSidecar(entry,"debug-restored")!=null
  try{
   if(currentPolicy(store,entry))store.readSidecar(entry,if(restored)"original-verified" else "original-report")?.let{
    val cache=StoredReportSchema.cache(it,entry.driver,entry.date,true)
    return privateSafeSummary(store,entry,Summary(cache.text,false))
   }
  }catch(_:IOException){}
  val original=sourceReport(store,entry,cancelled)
  if(original.finished)return null
  if(cancelled())throw IOException("Cancelled")
  if(!currentPolicy(store,entry))return original
  try{
   val fields=linkedMapOf<String,ByteArray>()
   originalFields(store,entry,original,fields)
   if(fields.isNotEmpty())store.writeSidecars(entry,fields)
  }catch(_:IOException){}
  return original
 }

 @JvmStatic @Synchronized fun originalDetails(store:LogArchive,entry:LogArchive.Entry):String{
  return try {
   val result=originalSummary(store,entry){false}
   if(result==null)"Original source report unavailable (finished report only)."
   else TimeCorrections.values(result.times).mapIndexed{i,value->TimeCorrections.LABELS[i]+": "+value}.joinToString("\n")
  }catch(_:Exception){"Original source report unavailable."}
 }

 private fun sourceReport(store:LogArchive,entry:LogArchive.Entry,cancelled:()->Boolean):Summary {
  val date=entry.date
  val stamp="Date: "+date.format(DateTimeFormatter.BASIC_ISO_DATE)
  if(cancelled())throw IOException("Cancelled")
  val current=currentPolicy(store,entry)
  val token=if(current)null else store.prepareExport(listOf(entry),LogArchive.Scope.DAILY)
  fun source()=if(token==null)store.openZip(entry) else store.openPrepared(token)
  try {
  val saved=ZipInputStream(source()).use{ zip->
   val first=zip.nextEntry
   if(first!=null && !first.isDirectory && first.name=="cisExport-report.txt"){
    val out=java.io.ByteArrayOutputStream()
    val buf=ByteArray(4096)
    while(true){
     if(cancelled())throw IOException("Cancelled")
     val n=zip.read(buf)
     if(n<0)break
     if(out.size()+n>LIMIT)throw IOException("Archived report too large")
     out.write(buf,0,n)
    }
    if(zip.nextEntry==null)out.toString("UTF-8").removePrefix(LEGACY) else null
   }else null
  }
  val result=if(saved!=null) {
   if(saved.lineSequence().firstOrNull()!=stamp)throw IOException("Archived report date mismatch")
   Summary(saved,true)
  }else{
   val draft=source().use{Extractor.read(it,date,cancelled)}
   Summary(draft.text("[PENDING SIGNATURE]").removeSuffix("[PENDING SIGNATURE]\n"),false)
  }
  if(cancelled())throw IOException("Cancelled")
  FinishedReportSchema.validateText(result.times,date,result.finished,result.finished)
  return privateSafeSummary(store,entry,result)
  }finally{if(token!=null)store.discardPrepared(token)}
 }
}

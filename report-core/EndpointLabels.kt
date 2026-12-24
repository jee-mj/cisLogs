// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs.report

import java.io.InputStream
import java.time.LocalDate

/** Only the two selected, nonconflicting lexical endpoints; raw labels are never stored in log ZIPs. */
object EndpointLabels {
 private val allowed=Regex("[\\p{L}\\p{M}\\p{N} .,&'’()/-]{1,160}")
 private val suspicious=Regex("(?i)(?:\\d[ .()-]*(?:\\d[ .()-]*){6,}|\\b\\d{1,5}\\s+[^\\r\\n]{1,60}\\b(?:street|st|road|rd|avenue|ave|drive|dr|lane|ln|court|ct|place|pl|crescent|cres|way|unit|suite|apt|apartment)\\b|\\b(?:patient|diagnosis|prescription|medical record|medicare|phone|mobile|contact|email|passport|password|pin|hiv|mental health)\\b)")
 private fun safe(value:String?):String? {
  val label=value?.trim()?.takeIf{it.isNotEmpty()}?:return null
  return label.takeIf{allowed.matches(it)&&!suspicious.containsMatchIn(it)&&!UNSAFE.containsMatchIn(it)}
 }

 internal fun site(company:String,suburb:String):String? {
  val c=safe(company)?:return null
  val suburbName=ReportUiPolicy.suburb(suburb).trim()
  if(!suburbName.matches(Regex("[\\p{L}\\p{M} .’'-]{1,60}"))||suspicious.containsMatchIn(suburbName))return null
  // Reject street/address-like suffixes without guessing a suburb.
  if(Regex("(?i)\\b(?:street|road|avenue|drive|lane|court|crescent|unit|suite|apartment)\\b").containsMatchIn(suburbName))return null
  return safe("$c $suburbName")
 }

 @JvmStatic fun capture(input:InputStream,date:LocalDate):ByteArray? = try {
  val draft=Extractor.read(input,date)
  val rows=listOf(draft.arrival to safe(draft.pickup),draft.delivery to safe(draft.destination))
  val text=rows.joinToString("\n",postfix="\n"){(time,label)->if(time!=null&&label!=null)"$time\t$label" else ""}
  if(rows.none{it.first!=null&&it.second!=null})null else text.toByteArray(Charsets.UTF_8)
 }catch(_:Exception){null}

 // Portable labels are externally supplied annotations, not authenticated source identity.
 @JvmStatic fun validAnnotation(value:String):Boolean = safe(value)==value
 @JvmStatic fun read(bytes:ByteArray):List<Pair<String,String>?> {
  if(bytes.size>1000)return listOf(null,null)
  val lines=bytes.toString(Charsets.UTF_8).split("\n")
  if(lines.size!=3||lines.last().isNotEmpty())return listOf(null,null)
  return lines.take(2).map{
   val parts=it.split("\t")
   if(parts.size!=2||!parts[0].matches(Regex("(?:[01][0-9]|2[0-3])[0-5][0-9]")))null
   else safe(parts[1])?.let{label->parts[0] to label}
  }
 }
}

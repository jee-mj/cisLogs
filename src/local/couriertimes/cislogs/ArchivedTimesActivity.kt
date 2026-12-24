// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.widget.*
import java.io.IOException
import java.io.UncheckedIOException
import java.time.LocalDate
import local.couriertimes.cislogs.report.ImportSession
import local.couriertimes.cislogs.report.ReportUiPolicy

class ArchivedTimesActivity:Activity(){
 private var current:ImportSession?=null
 private var prompt:AlertDialog?=null
 private var setupInProgress=false

 override fun onCreate(state:Bundle?){
  super.onCreate(state)
  window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
  if(android.os.Build.VERSION.SDK_INT>=33)setRecentsScreenshotEnabled(false)
  setupInProgress=state?.getBoolean("setupInProgress")==true
  if(!setupInProgress)loadArchive()
 }

 private var restoredLabels=false
 private fun loading(){
  setContentView(LinearLayout(this).apply{
   orientation=LinearLayout.VERTICAL;gravity=android.view.Gravity.CENTER
   addView(ProgressBar(this@ArchivedTimesActivity))
  })
 }

 private fun isCurrent(session:ImportSession):Boolean=current===session&&!isDestroyed&&!isFinishing

 private fun loadArchive(){
  val date=try{LocalDate.parse(intent.getStringExtra("date").orEmpty())}
   catch(_:java.time.DateTimeException){fail("Invalid archive date.");return}
  val id=intent.getStringExtra("entry").orEmpty()
  current?.cancel()
  val session=ImportSession();current=session
  loading()
  Thread({
   // Open and render the archive before constructing any input dialog. The
   // spinner leads directly to the chooser whenever the report is ready.
   val archive=try{AndroidVaultManager.open(this)}catch(_:IOException){
    runOnUiThread{if(isCurrent(session)&&session.takeResult()){
     setupInProgress=true
     startActivityForResult(Intent(this,ArchiveSetupActivity::class.java),703)
    }}
    return@Thread
   }
   try{
    if(!session.isActive())return@Thread
    val entry=archive.entries(date,date).firstOrNull{it.zip.name==id}
    if(entry==null){
     runOnUiThread{if(isCurrent(session)&&session.takeResult())fail("This backup no longer exists.")}
     return@Thread
    }
    if(!session.isActive())return@Thread
    val result=StoredTimes.load(archive,entry){!session.isActive()}
    val portableLabels=archive.readSidecar(entry,PortableDebugRecord.LABEL_ORIGIN)!=null
    if(!session.isActive())return@Thread
    val requireOdometer=AndroidVaultManager.safePreferences(this).getBoolean("odometer",true)
    val odometer=StoredTimes.readOdometerForShare(archive,entry).orEmpty()
    val signature=if(result.hasSignature)"" else
     ReportUiPolicy.rememberedSignature(AndroidVaultManager.readPrivatePreference(this,"signature").orEmpty()).orEmpty()
    runOnUiThread{if(isCurrent(session)&&session.takeResult())
     restoredLabels=portableLabels
     continueShare(session,archive,entry,result,requireOdometer,signature,odometer)
    }
   }catch(_:UncheckedIOException){
    runOnUiThread{if(isCurrent(session)&&session.takeResult())fail("Could not read this backup. No report was generated.")}
   }catch(_:Exception){
    runOnUiThread{if(isCurrent(session)&&session.takeResult())fail("Could not read this backup. No report was generated.")}
   }
  },"cis-open-report").apply{isDaemon=true;start()}
 }

 override fun onSaveInstanceState(state:Bundle){
  super.onSaveInstanceState(state);state.putBoolean("setupInProgress",setupInProgress)
 }
 override fun onActivityResult(request:Int,result:Int,data:Intent?){
  super.onActivityResult(request,result,data)
  if(request==703){setupInProgress=false;if(result==RESULT_OK)loadArchive() else finish()}
 }
 private fun cancelImport(){current?.cancel();current=null}
 override fun onDestroy(){cancelImport();prompt?.dismiss();prompt=null;super.onDestroy()}

 private fun fail(message:String){
  prompt?.dismiss()
  prompt=AlertDialog.Builder(this).setTitle("No report available").setMessage(message)
   .setPositiveButton("Close"){_,_->finish()}.setOnCancelListener{finish()}.show()
  prompt?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
 }

 private fun continueShare(session:ImportSession,archive:LogArchive,entry:LogArchive.Entry,
                           result:StoredTimes.Summary,requireOdometer:Boolean,signature:String,odometer:String){
  if(!isCurrent(session))return
  val step=result.shareStep(signature,odometer,requireOdometer)
  if(step==StoredTimes.ShareStep.SHARE){
   prompt?.dismiss();prompt=null
   launchShare(result.report(signature,odometer));return
  }
  val needsName=step==StoredTimes.ShareStep.NAME
  val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(24,8,24,8)}
  val field=EditText(this).apply{
   setSingleLine(true);isSaveEnabled=false
   importantForAutofill=android.view.View.IMPORTANT_FOR_AUTOFILL_NO
   inputType=if(needsName)android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
             else android.text.InputType.TYPE_CLASS_NUMBER
   if(!needsName)hint="Enter whole kilometres"
  }
  layout.addView(field)
  val dialog=AlertDialog.Builder(this).setTitle(if(needsName)"Name" else "Odometer")
   .setView(ScrollView(this).apply{addView(layout)})
   .setPositiveButton("Next",null).setOnCancelListener{cancelImport();finish()}.create()
  prompt=dialog;dialog.show()
  dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
  field.requestFocus()
  val button=dialog.getButton(AlertDialog.BUTTON_POSITIVE)
  button.setOnClickListener{
   val value=if(needsName)ReportUiPolicy.rememberedSignature(field.text.toString())?.takeIf{it.isNotEmpty()}
    else ReportUiPolicy.odometerKm(field.text.toString())?.toString()
   if(value==null){
    field.error=if(needsName)"Enter a single-line name (up to 120 characters)." else "Enter the reading in whole kilometres (up to 9 digits)."
    return@setOnClickListener
   }
   button.isEnabled=false;field.isEnabled=false
   Thread({
    val saved=try{
     if(needsName)AndroidVaultManager.writePrivatePreference(this,"signature",value)
     else StoredTimes.saveOdometer(archive,entry,value)
     true
    }catch(_:Exception){false}
    runOnUiThread{if(isCurrent(session)&&prompt===dialog){
     if(saved){
      (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
       .hideSoftInputFromWindow(field.windowToken,0)
      dialog.dismiss();prompt=null
      continueShare(session,archive,entry,result,requireOdometer,
       if(needsName)value else signature,if(needsName)odometer else value)
     }else{
      button.isEnabled=true;field.isEnabled=true
      field.error=if(needsName)"Could not save the name. Please try again." else "Could not save the odometer. Please try again."
      field.requestFocus()
     }
    }}
   },"cis-report-input").apply{isDaemon=true;start()}
  }
 }

 private fun launchShare(report:String,reviewed:Boolean=false){
  val hasLocation=report.lineSequence().any{it.matches(Regex("(?:First Arrival|Last Delivery): (?:[0-9]{4}|UNKNOWN) .+"))}
  val preferences=AndroidVaultManager.safePreferences(this)
  if(hasLocation&&!reviewed&&(restoredLabels||!preferences.getBoolean("endpoint_notice_seen",false))){
   prompt=AlertDialog.Builder(this).setTitle("Review report locations")
    .setMessage((if(restoredLabels)"Restored site labels are not authenticated. Check them against your records. " else "")+"Site labels may identify customers. Share only authorised information. Cancel to edit or remove any site label in the report.")
    .setNegativeButton("Cancel"){_,_->finish()}
    .setOnCancelListener{finish()}
    .setPositiveButton("Continue"){_,_->
     preferences.edit().putBoolean("endpoint_notice_seen",true).apply();prompt=null;launchShare(report,true)
    }.show()
   prompt?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
   return
  }
  try{
   startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply{
    type="text/plain";putExtra(Intent.EXTRA_TEXT,StoredTimes.shareText(report))
   },"Share report"))
   finish()
  }catch(_:android.content.ActivityNotFoundException){fail("No app is available to share this report.")}
 }
}

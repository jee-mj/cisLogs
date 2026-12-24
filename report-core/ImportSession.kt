// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs.report

class ImportSession {
 private var cancelled=false
 private var delivered=false
 @Synchronized fun isActive():Boolean = !cancelled && !delivered
 @Synchronized fun cancel(){cancelled=true}
 @Synchronized fun takeResult():Boolean {
  if(cancelled || delivered)return false
  delivered=true
  return true
 }
}

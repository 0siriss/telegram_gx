package org.telegram.max

import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment

/** Komet cfd56f587de366eadd0f02e39fd9b5eb99a77715: complaints.dart and chat_screen.dart. */
internal object MaxComplaint {
    data class Reason(val id: Int, val title: String)
    data class Target(val type: Int, val id: Long, val parentId: Long? = null) {
        init {
            require(type in 3..6 && id > 0)
            require((type == 6) == (parentId == null))
        }
        fun payload(reason: Int): JSONObject {
            require(reason != 0)
            return JSONObject().put("reasonId", reason).put("typeId", type)
                .put("ids", org.json.JSONArray().put(id)).also {
                    parentId?.let { parent -> it.put("parentId", parent) }
                }
        }
    }

    fun reasons(raw: JSONObject, type: Int): List<Reason> {
        val entries = raw.optJSONArray("complains") ?: return emptyList()
        // Do not guess another target type's reasons when the server omits this type.
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            if (entry.optInt("typeId") != type) continue
            val reasons = entry.optJSONArray("reasons") ?: return emptyList()
            return (0 until reasons.length()).mapNotNull { index ->
                val reason = reasons.optJSONObject(index) ?: return@mapNotNull null
                val id = reason.optInt("reasonId")
                val title = reason.optString("reasonTitle").trim()
                if (id == 0 || title.isEmpty()) null else Reason(id, title)
            }
        }
        return emptyList()
    }

    fun show(fragment: BaseFragment, target: Target) {
        val context = fragment.parentActivity ?: return
        val epoch = MaxClient.accountEpoch
        MaxClient.complaintReasons(target) { ticket, reasons -> AndroidUtilities.runOnUIThread {
            if (fragment.parentActivity !== context || MaxClient.accountEpoch != epoch) return@runOnUIThread
            if (ticket != null && !MaxClient.isComplaintCurrent(ticket)) return@runOnUIThread
            if (ticket == null || reasons.isEmpty()) {
                fragment.showDialog(AlertDialog.Builder(context).setTitle("Жалоба")
                    .setMessage("Не удалось загрузить причины жалобы. Попробуйте позже.")
                    .setPositiveButton("ОК", null).create())
                return@runOnUIThread
            }
            fragment.showDialog(AlertDialog.Builder(context).setTitle("Причина жалобы")
                .setItems(reasons.map { it.title }.toTypedArray()) { _, index ->
                    if (!MaxClient.isComplaintCurrent(ticket)) return@setItems
                    val reason = reasons[index]
                    fragment.showDialog(AlertDialog.Builder(context).setTitle("Отправить жалобу?")
                        .setMessage(reason.title)
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton("Отправить") { _, _ ->
                            if (!MaxClient.isComplaintCurrent(ticket)) return@setPositiveButton
                            MaxClient.sendComplaint(ticket, reason.id) { success -> AndroidUtilities.runOnUIThread result@{
                                if (fragment.parentActivity !== context || !MaxClient.isComplaintCurrent(ticket)) return@result
                                fragment.showDialog(AlertDialog.Builder(context).setTitle("Жалоба")
                                    .setMessage(if (success) "Жалоба отправлена" else "Не удалось подтвердить отправку жалобы. Автоматического повтора не будет.")
                                    .setPositiveButton("ОК", null).create())
                            } }
                        }.create())
                }.create())
        } }
    }
}

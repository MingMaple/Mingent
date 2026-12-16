package com.zmf.agent.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import com.zmf.agent.core.AppPaths
import com.zmf.agent.core.prefs.DrawerPrefs
import com.zmf.agent.core.store.SessionInventory
import com.zmf.agent.core.store.StorageStore
import org.json.JSONObject
import java.io.File

/**
 * 会话清单索引的**构建期只读导出入口**（只在 coexist 变体里编译与声明）。
 *
 * 触发（主机侧，不开界面、不进会话）：
 * ```
 * adb shell am broadcast -n io.github.mingmaple.mingent.dev/.debug.SessionInventoryReceiver \
 *     -a com.zmf.agent.debug.SESSION_INVENTORY --es k mingent-inventory
 * adb pull /sdcard/Android/data/io.github.mingmaple.mingent.dev/files/session_inventory.json
 * ```
 *
 * 为什么这样是安全的（四点，缺一不可）：
 * 1. **正式包没有这个类，也没有这条组件声明**：本文件在 `src/coexist/`，与
 *    `src/coexist/AndroidManifest.xml` 一起只并入 coexist 变体；release 包里 `am broadcast -n`
 *    直接报组件不存在，外部可触发面为 0。
 * 2. **只读**：走 `SessionLog.read(readOnly = true)`，不截半帧、不搬 `.corrupt/`，
 *    不写 `appdata/` 下任何文件，不碰 `sessions.idx.json` / `<id>.idx.json`，不改分页与窗口口径。
 * 3. **不开界面**：本工程没有自定义 Application，MainActivity 不启动，因此不建 ChatViewModel、
 *    不触发中断恢复补写、不启动任何前台服务——进程只为读文件而存在。
 * 4. **双门槛**：action 与 `--es k` 都必须对上；不对上直接返回，什么都不做。
 *
 * 唯一的写动作是把清单写到**自己的外部私有目录**（`getExternalFilesDir`），
 * 因为 `adb shell` 在 Android 14 上读不到 `filesDir`（`run-as` 对非 debuggable 包不可用），
 * 而外部私有目录 shell 可读（实测 `ext_data_rw` 组可列可读），`adb pull` 即可取走。
 */
class SessionInventoryReceiver : BroadcastReceiver() {

    companion object {
        /** 与 manifest 里声明的 action 一致。 */
        const val ACTION = "com.zmf.agent.debug.SESSION_INVENTORY"

        /** 触发口令：防误触（例如别的 App 乱发广播）。 */
        const val TOKEN_KEY = "k"
        const val TOKEN = "mingent-inventory"

        /** 导出物文件名：落在 `getExternalFilesDir(null)` 下。 */
        const val FILE_NAME = "session_inventory.json"

        /** logcat 摘要的 tag（`adb logcat -d -s MingentInv`）。 */
        const val TAG = "MingentInv"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        if (intent.getStringExtra(TOKEN_KEY) != TOKEN) {
            Log.w(TAG, "口令不符，忽略（action=" + intent.action + "）")
            return
        }
        val pending = goAsync()
        val app = context.applicationContext
        Thread {
            try {
                run(app)
            } catch (e: Exception) {
                Log.e(TAG, "导出失败：" + e)
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun run(context: Context) {
        val started = System.currentTimeMillis()
        val registry = StorageStore.loadRegistry(context)
        val options = SessionInventory.Options(
            sessionsDir = AppPaths.sessionsDir(context),
            storages = registry.storages.map { storage ->
                SessionInventory.StorageRoot(storage.id, StorageStore.rootFile(context, storage))
            },
            workspaces = registry.workspaces.map { space ->
                SessionInventory.WorkspaceRef(space.id, space.name, space.storageId)
            },
            archivedFilter = DrawerPrefs.loadArchivedFilter(context).name,
            ledgerRounds = ledgerRounds(context),
            app = appMeta(context)
        )
        val target = File(context.getExternalFilesDir(null), FILE_NAME)
        val result = SessionInventory.write(options, target)
        val summary = result.summary
        Log.i(
            TAG,
            "导出完成 会话=" + summary.sessions + " 损坏=" + summary.damaged +
                " 轮次和=" + summary.rounds + " 消息=" + summary.messages +
                " 图片=" + summary.images + " 含图片会话=" + summary.sessionsWithImages +
                " 文件=" + summary.files + " 失效文件=" + summary.missingFiles +
                " 耗时ms=" + (System.currentTimeMillis() - started) +
                " 落点=" + target.absolutePath + " 字节=" + target.length() +
                " 账本轮次=" + (options.ledgerRounds ?: -1)
        )
        for (space in summary.workspaces) {
            Log.i(
                TAG,
                "工作区 " + space.name + "(" + (space.id ?: "-") + ")：会话=" + space.sessions +
                    " 抽屉可见=" + space.drawerSessions + " 轮次=" + space.rounds +
                    " 展开按钮=" + (space.drawerSessions > SessionInventory.DRAWER_PREVIEW)
            )
        }
    }

    /** 应用身份：包名带 `.dev` 的共存版；debuggable 由系统标志位判定。 */
    private fun appMeta(context: Context): SessionInventory.AppMeta {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return SessionInventory.AppMeta(
            versionName = info.versionName ?: "",
            versionCode = info.versionCode,
            buildType = if (context.packageName.endsWith(".dev")) "coexist" else "release",
            debuggable = debuggable
        )
    }

    /**
     * `stats.json` 的 `total.rounds`（全局账本口径），只作对照。
     *
     * 不走 [com.zmf.agent.core.store.UsageLedger.load]：那会置内存态并做 seedHours 回填，
     * 对「只读导出」来说副作用过大。这里只读文件取一个数，读不到就返回 null。
     */
    private fun ledgerRounds(context: Context): Int? {
        val file = AppPaths.dataFile(context, "stats.json")
        if (!file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (root.optInt("version", 1) < 2) return@runCatching null
            root.optJSONObject("total")?.optInt("rounds", 0)
        }.getOrNull()
    }
}

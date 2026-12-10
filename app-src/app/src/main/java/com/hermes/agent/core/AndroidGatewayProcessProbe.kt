package com.hermes.agent.core

import android.os.Process
import java.io.File

/**
 * Asal [GatewayProcessProbe] — Android par process ki jaanch
 * /proc se hoti hai (asal gateway bhi wahi karta hai):
 * - ownPid: is process ka pid ([Process.myPid]).
 * - pidExists: /proc/<pid> ka hona. Jaanch na ho paye toh
 *   true (asal conservative vyavhaar — galat "mara hua"
 *   kabhi mat kaho).
 * - pidNamespace: /proc/self/ns/pid ka symlink target
 *   ("pid:[<inode>]") — namespace id wahi inode hai.
 */
object AndroidGatewayProcessProbe : GatewayProcessProbe {

    override fun ownPid(): Int = Process.myPid()

    override fun pidExists(pid: Int): Boolean {
        if (pid <= 0) return false
        return try {
            File("/proc/$pid").exists()
        } catch (e: Exception) {
            true
        }
    }

    override fun pidNamespace(): GatewayPidNamespace {
        return try {
            // ns symlink ka target "pid:[<inode>]" hota hai;
            // sirf ank wala hissa namespace id hai.
            val target = android.system.Os.readlink("/proc/self/ns/pid")
            val id = target.substringAfter('[', "").substringBefore(']', "")
            if (id.isNotEmpty()) {
                GatewayPidNamespace(id, supported = true)
            } else {
                GatewayPidNamespace(null, supported = false)
            }
        } catch (e: Exception) {
            GatewayPidNamespace(null, supported = false)
        }
    }
}

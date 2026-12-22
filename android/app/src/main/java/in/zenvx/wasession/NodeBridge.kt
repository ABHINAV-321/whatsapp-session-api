package `in`.zenvx.wasession

import android.util.Log

/**
 * JNI bridge to the embedded Node.js runtime.
 *
 * The native library "node-bridge" (built by the native/CMake part of this
 * project) links libnode and exposes:
 *
 *   Java_in_zenvx_wasession_NodeBridge_startNode
 *
 * which calls node::Start(argc, argv) and returns its exit code. It BLOCKS
 * for the whole lifetime of the Node process, so it must only ever be called
 * from the dedicated Node thread in [WABridgeService] (which runs in the
 * ":node" process). Node can only be started once per process; a restart
 * therefore means restarting the whole ":node" process (see the watchdog in
 * [WABridgeService]).
 */
object NodeBridge {

    private const val TAG = "NodeBridge"

    /** Non-null if libnode-bridge.so could not be loaded. */
    val loadError: String?

    init {
        loadError = try {
            System.loadLibrary("c++_shared")
            System.loadLibrary("node-bridge")
            null
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load libnode-bridge.so", t)
            t.message ?: t.javaClass.simpleName
        }
    }

    /**
     * Starts Node with [args] = [ "node", "<main.js path>", "<config path>" ].
     * Blocks until Node exits; returns Node's exit code.
     */
    external fun startNode(args: Array<String>): Int

    /** Safe wrapper: returns -1 instead of crashing if the .so is missing. */
    fun start(args: Array<String>): Int {
        if (loadError != null) {
            Log.e(TAG, "startNode skipped, native lib unavailable: $loadError")
            return -1
        }
        return try {
            startNode(args)
        } catch (t: Throwable) {
            Log.e(TAG, "startNode threw", t)
            -1
        }
    }
}

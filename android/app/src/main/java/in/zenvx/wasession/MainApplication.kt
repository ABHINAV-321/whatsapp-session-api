package `in`.zenvx.wasession

import android.app.Application

/** Plain Application class (no React Native). Lifecycle is owned by
 *  [WABridgeService] in the ":node" process. */
class MainApplication : Application()

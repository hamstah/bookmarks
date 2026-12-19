package dev.hamstah.bookmarks

import android.app.Application
import android.content.Context
import com.facebook.react.PackageList
import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost
import com.facebook.react.ReactNativeApplicationEntryPoint.loadReactNative
import android.content.res.Configuration
import expo.modules.ApplicationLifecycleDispatcher
import expo.modules.ExpoReactHostFactory

class MainApplication : Application(), ReactApplication {
    override val reactHost: ReactHost by lazy {
        ExpoReactHostFactory.getDefaultReactHost(context = this, packageList = PackageList(this).packages.apply {
            add(BookmarksPackage())
        })
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Install before any ContentProvider or Expo startup code can cache the RN client.
        configureUpdateNetworking()
    }

    override fun onCreate() {
        super.onCreate()
        Runtime.initialize(this)
        loadReactNative(this)
        ApplicationLifecycleDispatcher.onApplicationCreate(this)
        transfers.execute { maintenance(this) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ApplicationLifecycleDispatcher.onConfigurationChanged(this, newConfig)
    }
}

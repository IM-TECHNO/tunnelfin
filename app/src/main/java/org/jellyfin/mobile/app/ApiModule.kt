package org.jellyfin.mobile.app

import okhttp3.OkHttpClient
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.okhttp.OkHttpFactory
import org.jellyfin.sdk.createJellyfin
import org.jellyfin.sdk.model.ClientInfo
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

val apiModule = module {
    // Jellyfin API builder and API client instance
    single {
        createJellyfin {
            context = androidContext()
            clientInfo = ClientInfo(name = Constants.APP_INFO_NAME, version = Constants.APP_INFO_VERSION)
            // Use the shared OkHttp client so custom (e.g. Cloudflare Access) headers are applied
            val factory = OkHttpFactory(get<OkHttpClient>())
            apiClientFactory = factory
            socketConnectionFactory = factory
        }
    }
    single { get<Jellyfin>().createApi() }
}

package org.example.fireflyvpn.network

import org.example.fireflyvpn.data.model.ApiEnvelope
import org.example.fireflyvpn.data.model.ClientCatalogInfo
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Url

interface ApiService {
    
    @GET
    suspend fun getSubscription(
        @Url url: String,
        @Header("User-Agent") userAgent: String
    ): String
    
    @GET
    suspend fun getClientBootstrap(@Url url: String): ApiEnvelope<ClientCatalogInfo>
}

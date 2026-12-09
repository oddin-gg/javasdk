package com.oddin.oddsfeedsdk.api

import com.oddin.oddsfeedsdk.schema.rest.v1.RAHeroes

/**
 * The call for the Dota 2 heroes. Not part of the SDK's API: it is not on [ApiClient], so that
 * interface keeps the compiled shape it was published with and a class that implements it, in Java
 * or Kotlin, still compiles and links. [ApiClientImpl] implements both.
 */
interface HeroesApi {
    suspend fun fetchHeroes(): List<RAHeroes.Hero>
}

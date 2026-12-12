package mls.di

import authenticationUtils.SessionKeeper
import mls.KeyPackageApi
import mls.KeyPackageRepository
import mls.MlsIdentityRepository
import mls.PinCopyStore
import mls.RoomMlsStore
import mls.VaultPinCopyStore
import org.koin.core.module.dsl.bind
import org.koin.core.module.dsl.singleOf
import org.koin.core.qualifier.named
import org.koin.dsl.module
import uniffi.lidory_crypto_core.MlsStore

val mlsModule = module {
    singleOf(::RoomMlsStore) { bind<MlsStore>() }
    single<PinCopyStore> { VaultPinCopyStore(vault = get(named("vault"))) }
    singleOf(::MlsIdentityRepository) { bind<SessionKeeper>() }
    singleOf(::KeyPackageApi)
    singleOf(::KeyPackageRepository)
}

package channel.di

import channel.ChannelKeyAlerts
import channel.ChannelLeafRenewal
import channel.DirectChannelRepository
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

val channelModule = module {
    singleOf(::DirectChannelRepository)
    single {
        ChannelLeafRenewal(
            directChannelDao = get(),
            identityConflictDao = get(),
            blockedUserDao = get(),
            mlsIdentityRepository = get(),
            directMessageSender = get(),
            resendScheduler = get(),
        )
    }
    single {
        ChannelKeyAlerts(
            keyAlertDao = get(),
            userDao = get(),
            contactDao = get(),
            identityConflictDao = get(),
            mlsIdentityRepository = get(),
            contactRepository = get(),
            directChannelRepository = get(),
            wakeList = get(),
            keyPackageApi = get(),
        )
    }
}

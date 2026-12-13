package channel.di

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
}

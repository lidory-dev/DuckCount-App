package app.lidory.duckcount.groupList.di

import app.lidory.duckcount.groupList.viewmodel.CreateGroupViewModel
import app.lidory.duckcount.groupList.viewmodel.GroupBalanceViewModel
import app.lidory.duckcount.groupList.viewmodel.GroupDetailViewModel
import app.lidory.duckcount.groupList.viewmodel.GroupHistoryViewModel
import app.lidory.duckcount.groupList.viewmodel.GroupKeyVerificationViewModel
import app.lidory.duckcount.groupList.viewmodel.GroupListViewModel
import app.lidory.duckcount.groupList.viewmodel.GroupSettingsViewModel
import app.lidory.duckcount.groupList.viewmodel.GroupSettleUpViewModel
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

val groupListModule = module {
    viewModelOf(::GroupListViewModel)
    viewModelOf(::CreateGroupViewModel)
    viewModel { params ->
        CreateGroupViewModel(
            groupUuid = params[0],
            groupListCallBacks = get(),
        )
    }
    viewModelOf(::GroupDetailViewModel)
    viewModelOf(::GroupBalanceViewModel)
    viewModelOf(::GroupSettingsViewModel)
    viewModelOf(::GroupHistoryViewModel)
    viewModelOf(::GroupSettleUpViewModel)
    viewModelOf(::GroupKeyVerificationViewModel)
}

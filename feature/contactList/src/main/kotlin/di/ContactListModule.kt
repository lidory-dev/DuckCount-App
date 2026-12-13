package di

import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module
import viewmodel.BlockedUserListViewModel
import viewmodel.ContactDetailViewModel
import viewmodel.ContactKeyVerificationViewModel
import viewmodel.ContactListViewModel
import viewmodel.ContactRequestListViewModel
import viewmodel.ContactVerificationViewModel
import viewmodel.NewContactViewModel

val contactListModule = module {
    viewModelOf(::ContactListViewModel)
    viewModelOf(::ContactDetailViewModel)
    viewModelOf(::NewContactViewModel)
    viewModelOf(::ContactRequestListViewModel)
    viewModelOf(::ContactVerificationViewModel)
    viewModelOf(::BlockedUserListViewModel)
    viewModelOf(::ContactKeyVerificationViewModel)
}

package ru.prootonte

import kotlinx.coroutines.flow.MutableStateFlow

object ContainerServiceState {
    val running = MutableStateFlow(false)
    val starting = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val resources = MutableStateFlow(ContainerResourceSnapshot())
    val warning = MutableStateFlow<String?>(null)
}

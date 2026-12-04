package app.aaps.pump.apex.di

import app.aaps.pump.apex.link.ApexBleTransport
import app.aaps.pump.apex.link.ApexBleTransportImpl
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides

/** The Bluetooth link the driver talks through: the phone's Bluetooth in the app. */
@ContributesTo(AppScope::class)
@BindingContainer
object ApexLinkBindings {

    @Provides
    fun provideTransport(transport: ApexBleTransportImpl): ApexBleTransport = transport
}

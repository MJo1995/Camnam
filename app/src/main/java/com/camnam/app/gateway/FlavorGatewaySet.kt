package com.camnam.app.gateway

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Aggregates all flavor-specific gateway bindings so shared components and DI graph
 * verification can access or validate every contract through a single injection point.
 */
@Singleton
class FlavorGatewaySet @Inject constructor(
    val capabilities: FlavorCapabilities,
    val smsDispatch: SmsDispatchGateway,
    val callDispatch: CallDispatchGateway,
    val deviceAdmin: DeviceAdminGateway,
    val simMonitor: SimMonitorGateway,
    val trampolineLaunch: TrampolineLaunchGateway,
    val batteryAlert: BatteryAlertGateway,
    val remoteGps: RemoteGpsGateway,
)

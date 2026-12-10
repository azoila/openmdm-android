package com.openmdm.agent.network

import com.openmdm.agent.OpenMdmAgent
import com.openmdm.library.network.ServerCertificatePinner
import okhttp3.CertificatePinner

/**
 * Hands the installed [com.openmdm.agent.AgentConfig]'s pinning settings to
 * the library's [ServerCertificatePinner]. Returns `null` (pinning off) when
 * the host configured no host or no pins.
 */
object AgentCertificatePinner {

    fun fromConfig(): CertificatePinner? = ServerCertificatePinner.create(
        host = OpenMdmAgent.config.serverHost,
        pins = OpenMdmAgent.config.serverPins,
    )
}

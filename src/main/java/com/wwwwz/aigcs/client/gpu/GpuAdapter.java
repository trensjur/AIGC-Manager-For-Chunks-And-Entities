package com.wwwwz.aigcs.client.gpu;

/**
 * One graphics adapter reported by the operating system.
 * <p>
 * The identifiers are the PCI vendor / device / subsystem ids used by the
 * Windows per-application GPU preference. They are {@code null} for adapters
 * that are not real PCI devices (virtual displays, remote sessions, ...).
 */
public record GpuAdapter(String name, String vendorId, String deviceId, String subSysId, boolean discrete,
        boolean software, long memoryBytes) {

    /** Stable key used by the config to remember the selected adapter. */
    public String key() {
        return this.vendorId + "-" + this.deviceId + "-" + this.subSysId;
    }

    /**
     * Token used by the Windows {@code SpecificAdapter} preference:
     * {@code VendorId&DeviceId&SubSysId}, uppercase hex, no leading zeros.
     */
    public String preferenceToken() {
        return this.vendorId + "&" + this.deviceId + "&" + this.subSysId;
    }

    public boolean selectable() {
        return !this.software && this.vendorId != null && this.deviceId != null && this.subSysId != null;
    }
}

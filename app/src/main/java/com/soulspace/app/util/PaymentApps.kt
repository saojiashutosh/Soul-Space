package com.soulspace.app.util

/** Payment and banking apps are never listed for blocking and never touched by SoulSpace. */
object PaymentApps {
    private val packages = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "com.phonepe.app",
        "net.one97.paytm",
        "in.org.npci.upiapp", // BHIM
        "com.dreamplug.androidapp", // CRED
        "com.mobikwik_new",
        "com.freecharge.android",
    )

    private val keywords = listOf(
        "paisa", "phonepe", "paytm", "upi", "bhim", "razorpay", "payment", "wallet",
        "bank", "sbi", "hdfc", "icici", "axis", "kotak", "pnb", "yesbank", "idfc", "canara"
    )

    fun isPaymentApp(packageName: String): Boolean {
        if (packageName in packages) return true
        val p = packageName.lowercase()
        return keywords.any { p.contains(it) }
    }
}

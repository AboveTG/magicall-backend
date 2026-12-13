package com.gts.magicall.payment

import androidx.activity.ComponentActivity
import com.stripe.android.paymentsheet.PaymentSheet
import com.stripe.android.paymentsheet.PaymentSheetResult

class StripePaymentHandler(
    activity: ComponentActivity,
    private val onPaymentResult: (PaymentSheetResult) -> Unit
) {
    private val paymentSheet: PaymentSheet = PaymentSheet(activity, ::onPaymentSheetResult)

    private fun onPaymentSheetResult(result: PaymentSheetResult) {
        onPaymentResult(result)
    }

    fun presentPaymentSheet(clientSecret: String, merchantName: String = "MagiCall Santa") {
        val configuration = PaymentSheet.Configuration(
            merchantDisplayName = merchantName,
            allowsDelayedPaymentMethods = false
        )
        paymentSheet.presentWithPaymentIntent(clientSecret, configuration)
    }
}

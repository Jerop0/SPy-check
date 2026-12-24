package app.spycheck.cloud

import android.app.Activity
import android.content.Context
import android.util.Log
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class Offer(val productId: String, val title: String, val price: String, val period: String, val token: String, internal val product: ProductDetails)

/** Google Play subscriptions. The server checks and confirms each purchase; this only starts it. */
class Billing(context: Context, private val cloud: Cloud) {
    private val worker = Executors.newSingleThreadExecutor()
    private val _offers = MutableStateFlow<List<Offer>>(emptyList())
    val offers: StateFlow<List<Offer>> = _offers
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message
    private var current: Purchase? = null

    private val client = BillingClient.newBuilder(context.applicationContext)
        .setListener { result, purchases ->
            when (result.responseCode) {
                BillingClient.BillingResponseCode.OK -> purchases.orEmpty().forEach(::report)
                BillingClient.BillingResponseCode.USER_CANCELED -> Unit
                else -> _message.value = "Google Play could not finish the purchase. You were not charged."
            }
        }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    fun open() = client.startConnection(object : BillingClientStateListener {
        override fun onBillingSetupFinished(result: BillingResult) {
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                loadOffers()
                loadPurchases()
            } else {
                _message.value = "Google Play subscriptions are not available on this phone."
            }
        }

        override fun onBillingServiceDisconnected() = Unit
    })

    fun close() {
        client.endConnection()
        worker.shutdown()
    }

    private fun loadOffers() {
        val products = PRODUCTS.map { QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(BillingClient.ProductType.SUBS).build() }
        client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder().setProductList(products).build()) { result, details ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                _message.value = "Google Play did not send the prices. Please try again later."
                return@queryProductDetailsAsync
            }
            _offers.value = details.productDetailsList.flatMap { product ->
                // Plain base plans only: one price, no trial steps to explain.
                product.subscriptionOfferDetails.orEmpty().filter { it.offerId == null }.mapNotNull { offer ->
                    val phase = offer.pricingPhases.pricingPhaseList.lastOrNull() ?: return@mapNotNull null
                    Offer(product.productId, product.name, phase.formattedPrice, period(phase.billingPeriod), offer.offerToken, product)
                }
            }
        }
    }

    /** Finds purchases that never reached the server, for example because the app was closed. */
    private fun loadPurchases() {
        client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()) { result, purchases ->
            if (result.responseCode == BillingClient.BillingResponseCode.OK) purchases.forEach(::report)
        }
    }

    fun buy(activity: Activity, offer: Offer, accountId: String) {
        val item = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(offer.product).setOfferToken(offer.token).build()
        val flow = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(item)).setObfuscatedAccountId(accountId)
        // Changing plans replaces the old subscription and credits the unused time.
        current?.let {
            flow.setSubscriptionUpdateParams(
                BillingFlowParams.SubscriptionUpdateParams.newBuilder().setOldPurchaseToken(it.purchaseToken)
                    .setSubscriptionReplacementMode(BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITH_TIME_PRORATION).build(),
            )
        }
        client.launchBillingFlow(activity, flow.build())
    }

    private fun report(p: Purchase) {
        if (p.purchaseState == Purchase.PurchaseState.PENDING) {
            _message.value = "Your payment is on its way. The plan starts when it arrives."
            return
        }
        if (p.purchaseState != Purchase.PurchaseState.PURCHASED) return
        current = p
        worker.execute {
            try {
                cloud.reportPurchase(p.purchaseToken)
                _message.value = null
            } catch (e: ApiException) {
                _message.value = e.message
            } catch (e: IOException) {
                Log.w("Billing", "purchase not reported yet", e)
                _message.value = "Your purchase is safe. We will confirm it when you are online."
            }
        }
    }

    private fun period(iso: String) = when (iso) {
        "P1M" -> "per month"
        "P1Y" -> "per year"
        else -> iso
    }

    companion object {
        val PRODUCTS = listOf("spycheck_premium", "spycheck_family")
    }
}

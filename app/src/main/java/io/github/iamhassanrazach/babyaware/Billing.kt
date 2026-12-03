package io.github.iamhassanrazach.babyaware

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams

/**
 * The one-time "Premium" purchase, through Google Play Billing.
 *
 * Before this can work you must create an in-app product with the ID
 * [PRODUCT_ID] in the Play Console (see README.md). Until then, and in builds
 * run straight from Android Studio, [isReady] stays false and the app simply
 * keeps the free limits.
 *
 * `onChanged` may be called from a background thread.
 */
class PremiumBilling(private val appContext: Context, private val onChanged: () -> Unit) {

    companion object {
        const val PRODUCT_ID = "premium_unlock"
    }

    private var productDetails: ProductDetails? = null

    /** The price as Google Play formats it for this user, for example "4,99 €". */
    var priceText: String? = null
        private set

    val isReady: Boolean get() = productDetails != null

    private val client: BillingClient = BillingClient.newBuilder(appContext)
        .setListener { result, purchases ->
            // Called after the user finishes (or cancels) the purchase screen.
            if (result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
                handlePurchases(purchases, isFullList = false)
            }
        }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    fun connect() {
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    queryProduct()
                    refreshPurchases()
                }
            }

            override fun onBillingServiceDisconnected() {
                // Nothing to do: enableAutoServiceReconnection() reconnects for us.
            }
        })
    }

    /** Ask Google Play what this user owns. Call when the screen comes back to the front. */
    fun refreshPurchases() {
        if (!client.isReady) return
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()
        client.queryPurchasesAsync(params) { result, purchases ->
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                handlePurchases(purchases, isFullList = true)
            }
        }
    }

    /** Opens Google Play's purchase screen. Returns false if it could not be opened. */
    fun buy(activity: Activity): Boolean {
        val details = productDetails ?: return false
        val product = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details)
        val offerToken = details.oneTimePurchaseOfferDetailsList?.firstOrNull()?.offerToken
        if (!offerToken.isNullOrEmpty()) {
            product.setOfferToken(offerToken)
        }
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(product.build()))
            .build()
        return client.launchBillingFlow(activity, params).responseCode == BillingClient.BillingResponseCode.OK
    }

    fun close() {
        client.endConnection()
    }

    private fun queryProduct() {
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                listOf(
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(PRODUCT_ID)
                        .setProductType(BillingClient.ProductType.INAPP)
                        .build()
                )
            )
            .build()
        client.queryProductDetailsAsync(params) { result, queryResult ->
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                val details = queryResult.productDetailsList.firstOrNull()
                productDetails = details
                priceText = details?.oneTimePurchaseOfferDetailsList?.firstOrNull()?.formattedPrice
                onChanged()
            }
        }
    }

    /**
     * @param isFullList true when `purchases` is everything the user owns (so
     *   "not in the list" means "not owned", for example after a refund).
     */
    private fun handlePurchases(purchases: List<Purchase>, isFullList: Boolean) {
        var owned = false
        for (purchase in purchases) {
            if (!purchase.products.contains(PRODUCT_ID)) continue
            if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) continue
            owned = true
            if (!purchase.isAcknowledged) {
                // Google refunds purchases that are not acknowledged within three days.
                val params = AcknowledgePurchaseParams.newBuilder()
                    .setPurchaseToken(purchase.purchaseToken)
                    .build()
                client.acknowledgePurchase(params) { }
            }
        }
        if (owned || isFullList) {
            Prefs.setPurchased(appContext, owned)
            onChanged()
        }
    }
}

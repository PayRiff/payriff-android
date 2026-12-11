# Payriff Android SDK

Accept Payriff card payments in Android apps. Your server creates the order with its secret key and gives the app the order's `orderId` and `clientSecret`. The app shows `PayriffPaymentView`, a ready-made payment screen that pays the order with your **publishable key**, runs 3-D Secure in a native sheet and returns a typed `PayriffResult`. For a screen of your own, use the `PayriffCardForm` and `PayriffCardPaymentLauncher` it is built on.

- A ready-made payment view for Views, Compose and Java. By default it looks like the card part of Payriff's hosted payment page (pay.payriff.com); you can change its colours, sizes, texts and parts
- A native card form (Visa, Mastercard and mada), validated and formatted as the customer types, in Azerbaijani, English, Russian and Arabic (right-to-left), in the light and the dark theme
- Google Pay in the payment view, or as a standalone button, with Google's official button and the same 3-D Secure and status checks as a card
- Only the **publishable key** in the app: the secret key stays on your server
- Card data is encrypted on the device (AES-256-GCM, key wrapped with RSA-OAEP SHA-256 and Payriff's pinned key) and leaves it only as ciphertext
- Certificate pinning on every Client API call, and root/hooking detection that refuses card payments on a compromised device
- Device attestation with Google Play Integrity when Payriff asks for it, checked by Payriff's server, with nothing to code
- 3-D Secure in a native bottom sheet; survives rotation, theme changes and process death

Documentation of the Payriff API: <https://docs.payriff.com>

## Contents

- [Requirements](#requirements)
- [Installation](#installation)
- [How it works](#how-it-works)
- [Quick start](#quick-start)
- [Configuration](#configuration)
  - [Regions](#regions)
- [The payment view](#the-payment-view)
  - [Full screen, bottom sheet or dialog](#full-screen-bottom-sheet-or-dialog)
  - [Customise the payment view](#customise-the-payment-view)
  - [Match your design](#match-your-design)
  - [Your own texts and right-to-left](#your-own-texts-and-right-to-left)
  - [Payment view events](#payment-view-events)
- [Google Pay](#google-pay)
- [Device attestation](#device-attestation)
  - [Set it up in Payriff's dashboard](#set-it-up-in-payriffs-dashboard)
- [Build your own screen](#build-your-own-screen)
  - [The card form](#the-card-form)
  - [Customise the card form](#customise-the-card-form)
- [Order details](#order-details)
- [Handling the result](#handling-the-result)
- [Fulfil on your server](#fulfil-on-your-server)
- [Errors](#errors)
- [Helpers](#helpers)
- [Logging](#logging)
- [Platform notes](#platform-notes)
- [Known limitations](#known-limitations)
- [Example app](#example-app)
- [Troubleshooting](#troubleshooting)
- [Support](#support)
- [License](#license)

## Requirements

| | |
|---|---|
| Android | 7.0 (API 24) or newer, with Android System WebView or Chrome as the WebView provider (3-D Secure pages) |
| Build | `compileSdk` 34 or newer, Android Gradle Plugin 8.0 or newer, Java 17 toolchain |
| Kotlin | 1.9 or newer (the library is compiled for Kotlin API 2.0 and needs `kotlin-stdlib` 2.0.21) |
| Dependencies | `androidx.activity` 1.9.3+, `androidx.core` 1.13.1+, `androidx.fragment` 1.3.6+, `kotlinx-coroutines-android` 1.9.0+, `com.google.android.gms:play-services-wallet` 19.5.0+ (Google Pay), `com.google.android.play:integrity` 1.6.0+ (device attestation); resolved to your versions if newer |
| Payriff | A publishable key (`pr_pk_live_…`) for your application, with your package name in its Allowed app IDs in Payriff's dashboard |

## Installation

Payriff publishes the SDK to its own Maven repository, built from this repository by its release workflow:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://payriff.github.io/payriff-android/maven") {
            content { includeGroup("com.payriff") }
        }
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.payriff:payriff-android:1.2.0")
}
```

The coordinates stay the same when the SDK also goes to Maven Central; then the `maven(...)` line can go.

The library manifest is merged into your app automatically. It adds the `INTERNET` permission, the 3-D Secure activity, a small start-up provider (see [Platform notes](#platform-notes)) and the Google Pay API's `com.google.android.gms.wallet.api.enabled` meta-data. Google Play services' own manifests, which come with `play-services-wallet`, add `ACCESS_NETWORK_STATE`, a query for the Google Maps app, OpenGL ES 2.0 as a required feature, the optional `org.apache.http.legacy` library and Google's `GoogleApiActivity` (not exported); Play Integrity's `play:core-common` adds Google's `PlayCoreDialogWrapperActivity` (not exported). No ProGuard/R8 rules are required.

## How it works

1. **Your server creates the order** with its secret key: `POST https://api.payriff.com/api/v3/orders` (in region `KSA`, `https://api.gccpay.sa/api/v3/orders`) with the header `Authorization: <secret key>`. It returns the order's `orderId` and `clientSecret` (`pr_cs_…`) to the app. The SDK never creates orders and never sees the secret key.
2. **The app configures the SDK** once with its publishable key.
3. **The app shows `PayriffPaymentView`** with the `orderId` and the `clientSecret`. The view loads the order and shows its amount on the Pay button.
4. **The customer enters the card and taps Pay.** The SDK checks that the order is payable by card, encrypts the card, sends it, runs the bank's 3-D Secure step in its sheet and polls the status. The view passes the result to your listener.
5. **Your server fulfils the order** after it has confirmed the payment itself. See [Fulfil on your server](#fulfil-on-your-server).

Every call of the SDK goes to Payriff's Client API (`/api/v3/client/orders/…`) on the host of your [region](#regions) and environment, with the publishable key and the order's client secret only.

## Quick start

### 1. Return the order from your backend

```json
{
  "orderId": "7c9e6679-7425-40de-944b-e07fc1f90ae7",
  "clientSecret": "pr_cs_…"
}
```

### 2. Configure the SDK in `Application.onCreate`

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Payriff.configure(
            PayriffConfig(
                publishableKey = "pr_pk_live_…",
                environment = PayriffEnvironment.PRODUCTION,
            ),
        )
    }
}
```

Configure in `Application.onCreate`, not in an activity: if Android kills your process while the customer is in a bank app during 3-D Secure, the SDK resumes the payment and needs the configuration again.

### 3. Show the payment view

```xml
<!-- res/layout/activity_checkout.xml -->
<com.payriff.android.PayriffPaymentView xmlns:android="http://schemas.android.com/apk/res/android"
    android:id="@+id/paymentView"
    android:layout_width="match_parent"
    android:layout_height="match_parent" />
```

```kotlin
class CheckoutActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge() // the view pads itself for the system bars and the keyboard
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_checkout)
        val paymentView = findViewById<PayriffPaymentView>(R.id.paymentView)
        // Set the listener while the activity is created: a result that arrives after the activity was recreated
        // during 3-D Secure goes to the view with the same id, and to this listener.
        paymentView.onResultListener = PayriffCardResultCallback { result -> handle(result) }
        // The orderId and clientSecret your backend returned, passed in by the screen that opened this one.
        paymentView.setOrder(intent.getStringExtra("orderId")!!, intent.getStringExtra("clientSecret")!!)
    }
}
```

Declare the activity with `android:windowSoftInputMode="adjustResize"`, so that the keyboard does not cover the form. The view reads the order when it appears and shows its amount on the Pay button ("Pay 1.02 AZN"). Pay stays disabled until the order has loaded and the card form is complete. See [The payment view](#the-payment-view) for the details, and [Full screen, bottom sheet or dialog](#full-screen-bottom-sheet-or-dialog) for other ways to show it.

### 4. Handle the result

```kotlin
fun handle(result: PayriffResult) {
    when (result) {
        is PayriffResult.Success -> showReceipt(result.payment.orderId)
        is PayriffResult.Declined -> showMessage("The card was declined")
        is PayriffResult.Cancelled -> showMessage("The order was cancelled or has expired")
        is PayriffResult.Pending -> verifyOnBackend(result.payment.orderId)
        is PayriffResult.Failed -> showError(result.error) // Pay works again unless the error ended the order
    }
}
```

Only `Success` means paid, and only for your UI: fulfil the order on your backend, after the backend has confirmed it.

### Java

```java
// Application.onCreate
Payriff.configure(new PayriffConfig.Builder()
        .publishableKey("pr_pk_live_…")
        .environment(PayriffEnvironment.PRODUCTION)
        .build());

// Activity.onCreate
PayriffPaymentView paymentView = findViewById(R.id.paymentView);
paymentView.setOnResultListener(result -> {
    if (result.isSuccess()) {
        String paidOrderId = result.getPayment().getOrderId();
    }
});
paymentView.setOrder(orderId, clientSecret);
```

## Configuration

| `PayriffConfig` | Type | Default | Notes |
|---|---|---|---|
| `publishableKey` | `String?` | `null` | Your publishable key (`pr_pk_live_…`), trimmed. Safe to ship in the app. Missing or not a publishable key: every card call fails with `INVALID_CONFIG`. |
| `environment` | `PayriffEnvironment` | `PRODUCTION` | `PRODUCTION` or `SANDBOX`. With `region` it picks the API host; see [Regions](#regions). |
| `region` | `PayriffRegion` | `AZ` | `AZ` (`api.payriff.com`) or `KSA` (Saudi Arabia, GCC Pay, `api.gccpay.sa`). **`KSA` has no sandbox**; see [Regions](#regions). |
| `language` | `PayriffLanguage?` | `null` | Language of the form and the 3-D Secure sheet: `AZ`, `EN`, `RU` or `AR`. `null` uses the device language: `az*` gives `AZ`, `en*` `EN`, `ru*` `RU`, `ar*` `AR`, and any other language `EN` (`AR` with `region = KSA`). |
| `strings` | `PayriffStrings?` | `null` | Your own texts for every screen of the SDK; see [Your own texts and right-to-left](#your-own-texts-and-right-to-left). Not part of `toString()`. |
| `enableLogging` | `Boolean` | `false` | See [Logging](#logging) |
| `allowScreenCaptureInDebug` | `Boolean` | `false` | Debug builds only: lets screenshots and screen recordings capture the form and the 3-D Secure sheet, for QA. Release builds ignore it; see [Platform notes](#platform-notes). |
| `googlePay` | `PayriffGooglePayConfig?` | `null` | Google Pay in the payment view and the standalone button; `null` never offers it. See [Google Pay](#google-pay). `toString()` shows `googlePay=on` or `googlePay=off`. |
| `allowCompromisedDevices` | `Boolean` | `false` | **Debug builds only.** Lets card payments run on a rooted device, when a hooking framework is detected, or when the check cannot complete, with a warning, for development on test devices. The default refuses them with `DEVICE_COMPROMISED`. Release builds (the app is not debuggable) ignore it, with a warning, and refuse such devices, so leaving it on cannot reach production. See [Platform notes](#platform-notes). |

`Payriff.configure` may be called again; the new configuration applies to calls started afterwards. It never throws. A `publishableKey` that is not a publishable key, for example a secret key pasted by mistake, is logged as a warning (`Invalid configuration: …`, when logging is on). `PayriffConfig.toString()` is safe to log: the key appears as `pr_pk_live_***(<length>)`.

Every call needs `Payriff.configure` first; before it, card calls fail with `NOT_CONFIGURED`.

### Regions

`region` and `environment` pick the host of every card call. `PayriffConfig.apiBaseUrl` returns it. The regions are `AZ` (Azerbaijan) and `KSA` (Saudi Arabia, GCC Pay), the names Payriff.js uses. `PayriffRegion.SA` still works as a deprecated alias of `KSA` until 2.0.

| `region` | `environment` | API base URL | |
|---|---|---|---|
| `AZ` (default) | `PRODUCTION` | `https://api.payriff.com` | |
| `AZ` | `SANDBOX` | `https://sb-api.payriff.com` | Provisional until Payriff confirms the sandbox host |
| `KSA` | `PRODUCTION` | `https://api.gccpay.sa` | Saudi Arabia (GCC Pay) |
| `KSA` | `SANDBOX` | `https://api.gccpay.sa` | **No Saudi sandbox: production** |

```kotlin
Payriff.configure(
    PayriffConfig(
        publishableKey = "pr_pk_live_…",
        region = PayriffRegion.KSA,
    ),
)
```

> **Warning: region `KSA` has no sandbox.** With `region = PayriffRegion.KSA`, `environment = PayriffEnvironment.SANDBOX` still sends card payments to production (`https://api.gccpay.sa`), so they **charge real cards**. `configure` logs a warning for that combination (when logging is on): `Region ksa has no sandbox: card payments go to production (https://api.gccpay.sa) and charge real cards.`

Everything else is the same in both regions: the endpoints and headers, the publishable-key rule, the card encryption key, 3-D Secure and the results. Create the order through the same region's API (`https://api.gccpay.sa/api/v3/orders` for `KSA`): the SDK looks for it on that region's host.

## The payment view

`PayriffPaymentView` is the SDK's ready-made payment screen, a plain `View`. It shows the card form, a Pay button with the order's amount ("Pay 1.02 AZN"), the Mastercard and Visa badges, a "Proceed securely by PCI DSS" line and a "Powered by Payriff" footer, like the card part of pay.payriff.com.

| `PayriffPaymentView` | |
|---|---|
| `setOrder(orderId, clientSecret)` | The order your server created. Another order resets the view; the same order again changes nothing. |
| `onResultListener` | A `PayriffCardResultCallback` that receives the results on the main thread |
| `style` | A `PayriffPaymentViewStyle`: see [Customise the payment view](#customise-the-payment-view) |
| `language` | The language of the view and its form; `null` uses `PayriffConfig.language`, then the device language |
| `orderId`, `isProcessing` | The order passed to `setOrder`; `true` from Pay until its result, 3-D Secure included |

- **Loading.** The view reads the order with `Payriff.retrieveOrder` when it appears on screen. The Pay button is dimmed and disabled while the order loads, when the order cannot be paid by card or did not load (an error line under the button says why), while the form is incomplete, and while paying, when a spinner replaces its title. If the order does not load for a reason that is not fatal, such as `NETWORK_ERROR`, the view tries again the next time it appears.
- **Paying.** Pay confirms the payment like `PayriffCardPaymentLauncher.confirm`, with a launcher of its own: you need none.
- **Results.** `onResultListener` receives the result of every payment attempt, and once a fatal error that ends the order while it loads (`error.isFatal`, for example an expired client secret). A result that arrives while no listener is set waits until you set one.
- **After a result.** After a result with a status (`Success`, `Declined`, `Cancelled` or `Pending`), the view does not pay the order again. A fatal error and `ORDER_NOT_PAYABLE` end the order as well, and the error line says why. Any other failure keeps the order payable and Pay enabled, so the customer can try again; `error.isRetryable` tells whether that can help (`PAYMENT_FAILED`, `NETWORK_ERROR`). If you close the view after such a failure, show it again later with the same `orderId` and `clientSecret`.
- **Where.** Show it in a `ComponentActivity` (an `AppCompatActivity` or `FragmentActivity` is one), in one of its fragments or dialogs, or in Compose with `AndroidView`. Elsewhere Pay fails with `PRESENTATION_FAILED`. Call `Payriff.configure` before you show it.
- **Recreation.** Give the view an id, and set `onResultListener` while the activity is created. The 3-D Secure sheet's result is registered with the activity under a key made from the view's id, so a result that arrives after the activity was recreated during 3-D Secure goes to the view with the same id. In Compose, declare the id in `res/values/ids.xml` (`<item name="paymentView" type="id" />`) and set it in the factory: `AndroidView(factory = { context -> PayriffPaymentView(context).apply { id = R.id.paymentView } })`.

### Full screen, bottom sheet or dialog

**Full screen.** Give the view the whole screen of an activity, as in the [quick start](#3-show-the-payment-view), or of a fragment. It scrolls when the keyboard is up and keeps the footer at the bottom when there is room. It pads its content for the system bars, the display cutout and the keyboard from the window insets it receives, so it works edge to edge; when a parent already applies and consumes the insets, it adds nothing.

**Bottom sheet or dialog.** In a parent that gives it only the height it needs, such as a bottom sheet or a dialog, the view is as tall as its content and scrolls when the screen is shorter than that. Host it in a `BottomSheetDialogFragment` (Material Components) or in a `DialogFragment`: when the activity is recreated during 3-D Secure, the fragment comes back with the view and its id, so the view receives the result. In a bottom sheet, put the view in a `NestedScrollView`, so that the sheet and the form scroll together when the keyboard leaves too little room. A Material 3 bottom sheet that draws edge to edge makes room for the navigation bar and the keyboard itself but passes the window insets on to its content: stop them before the view, as below, or the view adds them again.

```xml
<!-- res/layout/payment_sheet.xml -->
<androidx.core.widget.NestedScrollView xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="wrap_content">

    <com.payriff.android.PayriffPaymentView
        android:id="@+id/paymentView"
        android:layout_width="match_parent"
        android:layout_height="wrap_content" />
</androidx.core.widget.NestedScrollView>
```

```kotlin
/** The payment view in a bottom sheet. For a dialog, extend DialogFragment instead; the rest stays the same. */
class PaymentSheet : BottomSheetDialogFragment() {

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.payment_sheet, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // The sheet makes room for the navigation bar and the keyboard: the view inside needs no insets.
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, _ -> WindowInsetsCompat.CONSUMED }
        val paymentView = view.findViewById<PayriffPaymentView>(R.id.paymentView)
        // Shows the sheet's own background, rounded corners included.
        paymentView.style = PayriffPaymentViewStyle(backgroundColor = Color.TRANSPARENT)
        paymentView.onResultListener = PayriffCardResultCallback { result ->
            (requireActivity() as CheckoutActivity).handle(result)
            dismiss()
        }
        val order = requireArguments()
        paymentView.setOrder(order.getString("orderId")!!, order.getString("clientSecret")!!)
    }
}

// In your AppCompatActivity or FragmentActivity:
PaymentSheet()
    .apply { arguments = bundleOf("orderId" to order.orderId, "clientSecret" to order.clientSecret) }
    .show(supportFragmentManager, "payment")
```

The view paints its own background (`#FCFCFD`, `#222224` in the dark theme). In a sheet or a dialog, set `backgroundColor` to `Color.TRANSPARENT` to show theirs, as above, or give them the same colour.

### Customise the payment view

Set `style` to a `PayriffPaymentViewStyle`. Every property is optional; what you leave out keeps Payriff's default:

```kotlin
paymentView.style = PayriffPaymentViewStyle(
    buttonColor = getColor(R.color.brand),
    buttonCornerRadius = 26f,                             // dp
    buttonHeight = 52f,                                   // dp
    buttonTextStyle = PayriffTextStyle(weight = PayriffTextStyle.BOLD), // keeps 16 sp and white
    payButtonLabel = "Pay now",                           // "Pay now 1.02 AZN"
    showPoweredBy = false,
    formStyle = PayriffCardFormStyle(
        layout = PayriffCardFormLayout.STACKED,
        focusedBorderColor = getColor(R.color.brand),
        cornerRadius = 14f,
    ),
)
```

| Property | Default |
|---|---|
| `backgroundColor` | `#FCFCFD`; `#222224` in the dark theme |
| `padding` | 20 dp on every side. The view adds the system bars, the display cutout and the keyboard from the window insets it receives. |
| `buttonColor` | Payriff's brand colour `#4DBDC6` |
| `buttonTextStyle` | 16 sp semibold, white; a `PayriffTextStyle` you set is merged over it. The spinner shown while paying takes its colour. |
| `buttonHeight`, `buttonCornerRadius` | 44 dp (taller with large text) and 16 dp |
| `payButtonLabel` | `null`: "Pay" in the view's language ("Ödə", "Оплатить"). Your word is shown as it is in every language, followed by the amount and the currency ("Pay now 1.02 AZN"), and alone while the amount is unknown. A blank text keeps "Pay". |
| `secondaryTextColor` | `#76787F`: the secure line and the footer, 12 sp regular |
| `showBadges` | `true`: the Mastercard and Visa badges under the button |
| `showSecureNote` | `true`: the lock and "Proceed securely by PCI DSS" |
| `secureNoteText` | `null`: "Proceed securely by PCI DSS" in the view's language. Your text is shown as it is in every language; a blank text keeps the default. |
| `showPoweredBy` | `true`: "Powered by" and the Payriff logo at the bottom. In the dark theme the logo's wordmark is light (`#E1E4E8`). |
| `formStyle` | `PayriffCardFormStyle()`: see [Customise the card form](#customise-the-card-form). Its `errorColor` and `errorTextStyle` also style the error line under the Pay button. |

Colours you set are used in both themes. A `PayriffTextStyle` is merged over the default: what you leave out keeps it, so `buttonTextStyle = PayriffTextStyle(color = …)` changes only the colour. The space between the parts is fixed, as on the hosted page: the button 24 dp below the form, the badges 24 dp below the button, the secure line 20 dp below the badges (24 dp below the button without them) and the footer at least 24 dp below the rest. Changing `style` keeps what the customer typed. From Java, use `new PayriffPaymentViewStyle.Builder()…build()`.

### Match your design

These options are off by default, so the view looks as above until you set one:

```kotlin
paymentView.style = PayriffPaymentViewStyle(
    payButtonTitle = "Pay €12",                    // the whole text: no amount is added
    cornerSmoothing = 0.6f,                        // 0 (circular corners) … 1, as Figma's corner smoothing
    buttonDisabledColor = getColor(R.color.button_disabled),
    buttonDisabledTextColor = getColor(R.color.button_disabled_text),
    badgeBorderColor = getColor(R.color.hairline),
    formStyle = PayriffCardFormStyle(brandMarkBorderColor = getColor(R.color.hairline)),
)
```

| Property | Default |
|---|---|
| `payButtonTitle` | `null`. When set, it is the Pay button's whole text, trimmed, in every state: no amount or currency is added, even while the order loads, and the spinner still replaces it while paying. It wins over `payButtonLabel`. **The SDK charges the order's real amount**: Google Pay's sheet and the bank's 3-D Secure page show it, but on your button showing the customer what is really charged is up to you. |
| `cornerSmoothing` | `0`: circular corners. From 0 to 1 it smooths the corners like Figma's corner smoothing: the Pay button, the badges, and the form's outlines and brand mark box unless `formStyle.cornerSmoothing` is set. Google's Pay button, the 3-D Secure sheet and system dialogs keep their own shape. |
| `buttonDisabledColor`, `buttonDisabledTextColor` | `null`: a disabled Pay button is dimmed to 50%. With either set it is drawn at full opacity in these colours, using `buttonColor` or the title's colour for the one you leave out. |
| `badgeBorderColor` | `#ECEEF0`: the frames of the Mastercard and Visa badges. In the view it also colours the brand mark box in the card number field, unless `formStyle.brandMarkBorderColor` is set. |

### Your own texts and right-to-left

`PayriffStrings` replaces any text the SDK shows: the form's labels, placeholders and errors, the Pay button's word, the secure line, the footer, the wallet divider, the error lines and the 3-D Secure sheet. Use it for a language the SDK does not have, or for your own wording. Every field is optional.

```kotlin
val strings = PayriffStrings(
    pay = "Öde",                                   // "Öde 10.50 AZN"
    numberInvalid = "Kart numarası geçersiz",
    poweredBy = "Payriff ile güvenli ödeme",       // the logo replaces "Payriff"
    errorMessages = mapOf(PayriffErrorCode.NETWORK_ERROR to "İnternet bağlantısı yok"),
)
Payriff.configure(PayriffConfig(publishableKey = "pr_pk_live_…", strings = strings)) // every screen
paymentView.strings = strings.copy(sheetTitle = "Ödeme")                             // this view and its sheets
```

- Each text is the view's `strings`, then `PayriffConfig.strings`, then the built-in text in the effective language. A text is shown exactly as you give it; a blank one counts as not set. The style's own texts still win: `payButtonTitle` and `payButtonLabel` over `pay`, `secureNoteText` over `secureNote`, `walletDividerText` over `orPayByCard`, and the form style's `holderLabel` and `cardLabel` over `holderLabel` and `cardInformationLabel`.
- `poweredBy`: the logo replaces its first "Payriff"; a text without "Payriff" is followed by the logo.
- `errorMessages` sets the on-screen text of an error line per `PayriffErrorCode`, for example `SESSION_EXPIRED` under the Pay button or `NETWORK_ERROR` for a 3-D Secure page that does not load. `PayriffError.message` in results is unchanged: it stays an English text for developers.
- **Right-to-left.** The form, the view and the 3-D Secure sheet follow the layout direction, and are right-to-left in Arabic too: the brand mark moves to the trailing side, expiry and CVC swap places, and labels and errors start at the right. The card number, expiry and CVC always read left-to-right. Android lays out right-to-left only in apps with `android:supportsRtl="true"` in their manifest.
- From Java: `new PayriffStrings.Builder().pay("Öde").errorMessage(PayriffErrorCode.NETWORK_ERROR, "…").build()`.

### Payment view events

```kotlin
paymentView.setOnPaymentStartedListener { method -> analytics.log("payment_started", method.name) } // CARD or GOOGLE_PAY
paymentView.setOnOrderLoadedListener { order -> showTotal(order.amount, order.currency) }
paymentView.setOnLoadFailedListener { error -> offerAnotherWayToPay(error) }
```

- `onPaymentStarted` runs once per attempt, before anything is sent: when Pay is tapped with a valid form, or when the Google Pay button is tapped, before its sheet opens.
- `onOrderLoaded` runs after every successful load of the order, also when it cannot be paid by card, as soon as the view shows the order.
- `onLoadFailed` runs when the view gets no order: every failed load, and once per order with `DEVICE_COMPROMISED` on a compromised device. A fatal error still also goes to `onResultListener`, once.
- They run on the main thread. Set them when you create the view, before `setOrder`.

## Google Pay

`PayriffPaymentView` shows Google Pay above the card form, and `PayriffGooglePayButton` is a standalone Google Pay button for a screen of your own. Both use Google's official button and the Google Pay API (`play-services-wallet`), and pay through the same Client API as a card: the Google Pay token goes to `/pay` with `method` `GOOGLE_PAY`, then 3-D Secure, when the bank asks for it, and the status checks run as for a card. The result is the usual `PayriffResult`.

**Before you start.** Approval is your job: in the [Google Pay & Wallet Console](https://pay.google.com/business/console), get production access for your app, with the integration type **Gateway**. The token is tokenized for Payriff's gateway: when Payriff's order carries a `googlePay` object, its `gateway` and `gatewayMerchantId` are used; **when it has none, set `gatewayMerchantId` in `PayriffGooglePayConfig`** (ask Payriff for it), or Google Pay does not show. The SDK's manifest already enables the Google Pay API (`com.google.android.gms.wallet.api.enabled`), and it is merged into your app. The Payriff sandbox has no wallets: Google Pay is offered for production orders only, and charges real cards.

```kotlin
Payriff.configure(
    PayriffConfig(
        publishableKey = "pr_pk_live_…",
        googlePay = PayriffGooglePayConfig(
            merchantId = "BCR2DN4T…",      // optional: your Google merchant ID from the console
            merchantName = "Example Shop", // optional: else the order's merchant name, else your app's label
            gatewayMerchantId = "PRF0001", // needed when Payriff's orders have no googlePay object
            // gateway = "payriff",        // the default; the order's gateway wins when it has one
        ),
    ),
)
```

`googlePay = null`, the default, never offers Google Pay. The Google Pay environment is `TEST` with the sandbox host (`https://sb-api.payriff.com`) and `PRODUCTION` otherwise. From Java: `new PayriffConfig.Builder()….googlePay(new PayriffGooglePayConfig.Builder().merchantId(merchantId).gatewayMerchantId("PRF0001").build())`.

**When it shows.** Your config decides, not the order's `paymentMethods`: the Google Pay button appears only once all of these are known: `googlePay` is set; the device is not compromised; the order's status is `CREATED` or `PENDING`, with an amount and a currency; a gateway merchant id comes from the order's `googlePay` or from `PayriffGooglePayConfig.gatewayMerchantId`; and Google Pay's `isReadyToPay` says the device can pay with Visa or Mastercard. Until then the payment view is the card screen alone. With logging on, one debug line per order says why, for example `Google Pay offered: false (no gatewayMerchantId)`. Whether Payriff accepts the token for the order is decided at `/pay`: if it does not, that payment fails there.

**In the payment view.** The button sits at the top, then "Or pay by card" between two lines, then the card form. With `walletPlacement = PayriffWalletPlacement.BELOW_PAY_BUTTON` it sits 12 dp below Pay instead, above the error line, the badges and the secure line, and there is no divider (`showWalletDivider` and `walletDividerText` then do nothing). Without its own `height` the button is exactly as high as Pay, at every font scale; Pay's title stays one line, and a long title is truncated. The button does not wait for the order: `isReadyToPay` runs alongside the order read, and as soon as it says yes the button appears in its place, without animation, dimmed and disabled until the order arrives. The order is shown as soon as it arrives, never held for `isReadyToPay`: it enables the button, or hides it (and the divider) when Google Pay cannot take the order or the order did not load. A yes up to 1 s after the order still shows the button; a later answer is ignored for that order (`Google Pay offered: false (the device check did not answer in time)`). While any payment runs, the form is locked, Pay shows its spinner and the Google Pay button is dimmed. The Google Pay result goes to `onResultListener` like a card result. Closing the Google Pay sheet reports nothing, so the customer can try again or pay by card. For an order without `CARD`, Pay stays disabled ("This order cannot be paid by card") and Google Pay stays usable.

**Button style.** Google's brand rules allow nothing else to draw the Google Pay mark, so the button is always Google's `PayButton`, with these options (`PayriffPaymentViewStyle.googlePayButton`, or `PayriffGooglePayButton.style`):

| `PayriffGooglePayButtonStyle` | Default |
|---|---|
| `type` | `PLAIN`: the mark alone. `BUY`, `PAY`, `CHECKOUT`, `BOOK`, `DONATE`, `ORDER` and `SUBSCRIBE` add Google's localized text. |
| `theme` | `AUTOMATIC`: a dark button in the light theme and a light one in the dark theme. Or `DARK`, `LIGHT`. |
| `cornerRadius` | `null`: the payment view's `buttonCornerRadius` (16 dp), or 16 dp in the standalone button. A negative value counts as 0. |
| `height` | `null`: in the payment view, exactly the Pay button's height as laid out (`buttonHeight`, 44 dp, or more at a large font scale); 44 dp in the standalone button. At least 40 dp. |

The payment view's style also has `walletPlacement` (`TOP`; `BELOW_PAY_BUTTON` puts the button under Pay, without the divider), `walletDividerText` (`null`: "Or pay by card" in the view's language; trimmed) and `showWalletDivider` (`true`).

```kotlin
paymentView.style = PayriffPaymentViewStyle(
    googlePayButton = PayriffGooglePayButtonStyle(type = PayriffGooglePayButtonType.BUY, theme = PayriffGooglePayButtonTheme.DARK),
    walletDividerText = "or pay with a card",
)
```

**Standalone button.** `PayriffGooglePayButton` is a `View` for your own screen, for example next to a `PayriffCardForm`:

```kotlin
val googlePay = findViewById<PayriffGooglePayButton>(R.id.googlePayButton)
googlePay.setOnAvailabilityChangeListener { available -> orSeparator.isVisible = available }
googlePay.setOnResultListener { result -> handle(result) }
googlePay.setOrder(order.orderId, order.clientSecret)
```

It loads the order when it appears, shows nothing (zero size, `onAvailabilityChange(false)`) while Google Pay is not offered, and runs Google Pay when tapped. Closing the Google Pay sheet returns `Cancelled(USER_CLOSED)` with the order id and status `UNKNOWN`. An order that does not load is not reported: the button just does not show. Like the payment view, it needs a `ComponentActivity` host and an id, and the listeners set while the activity is created: the Google Pay and 3-D Secure sheets' results come back through the activity's `ActivityResultRegistry`, and a Google Pay result that arrives after the activity was recreated pays only the order its sheet was opened for.

**Errors and security.** `WALLET_FAILED` means that Google Pay reported an error (`Google Pay failed (status 10).`), returned no token or could not be shown. It is not retryable and not fatal: nothing was charged, and the order may still be paid by card. The device-integrity check also runs for Google Pay: when the button appears, on tap and right before the token is sent. The token and Google's `PaymentData` are never logged; in the HTTP details `encryptedMessage` shows as `***(<length>)`, and the `/pay` request carries no `x-secret-key`.

## Device attestation

When device attestation is on for your Payriff application, every payment proves to Payriff's server that it comes from your genuine app on a genuine Android device. The proof is a token signed by Google ([Play Integrity](https://developer.android.com/google/play/integrity), Standard API), which the device cannot forge. The root and hooking checks of [Platform notes](#platform-notes) stay as they are; the token adds Google's verdict.

- **Nothing to code.** There is no API and no option. Payriff's order says when to attest, and the SDK reads it itself. You set attestation up yourself in [Payriff's dashboard](#set-it-up-in-payriffs-dashboard). While its mode is `OFF`, nothing changes: `/pay` carries no attestation header.
- **What it does.** Every `/pay`, card and Google Pay, carries a fresh token bound to the order. Each attempt gets its own, including the retries, because Google decodes a token only once. The token provider is prepared in the background when the order is read, so Pay waits less.
- **Devices without Google Play**, for example Huawei: the SDK sends the reason, `PLAY_SERVICES_UNAVAILABLE`, instead of a token. In `ENFORCE`, Payriff accepts them only with **Allow devices without Google Play**.
- **Payments are never blocked on the device.** When no token comes within 10 s, or Play Integrity fails, the payment goes on with the reason, and Payriff's server decides. If Payriff refuses the device, which only `ENFORCE` does, the payment fails with `DEVICE_COMPROMISED` (not retryable, not fatal). `PayriffPaymentView` then shows "Card payments aren't available on this device for security reasons" and keeps Pay disabled for that order, and `PayriffGooglePayButton` hides.

### Set it up in Payriff's dashboard

1. **Publishable key → Allowed app IDs:** add your app's package name (its `applicationId`, exactly). Without it Payriff can't recognise your app, and `ENFORCE` can't be turned on. When the list is not empty, an app that is not on it can't use the key: HTTP 401, `UNAUTHORIZED`.
2. **Your application → Device attestation:**
   - **Mode:** `OFF`, `MONITOR` or `ENFORCE`. `MONITOR` never blocks a payment; it only records the results. The page shows the statistics of the last 7 days: the passes and the reasons of the failures.
   - **Android certificate SHA-256**, optional. Without one, only builds installed from Google Play pass, the internal and closed testing tracks included. With one, Payriff compares it with the certificate digest that Google reports. Find it in Play Console → App integrity → App signing key certificate → SHA-256; with Play App Signing that is Google's signing key, not your upload key. Enter it as `AA:BB:…` hex or as base64url (43 characters); up to 5 certificates.
   - **Allow installs outside Google Play**, only together with a certificate: debug builds, Firebase App Distribution and directly installed builds signed with that certificate pass too.
   - **Allow devices without Google Play**, for example Huawei: payments that carry `PLAY_SERVICES_UNAVAILABLE` pass.
3. **Turn it on in this order:**
   1. `MONITOR` for 1–2 weeks, and watch the statistics.
   2. Make sure all your active users run an SDK version with attestation, 1.1.0 or later: `ENFORCE` blocks the payments of older versions (code `14032`). Force an update if needed.
   3. Then `ENFORCE`. It can't be turned on without a pass in the last 7 days. Changing the certificate or **Allow installs outside Google Play** sets the mode back to `MONITOR` and restarts the 7 days.

> **`ENFORCE` also blocks web payments** of the same Payriff application (Payriff.js in a browser). Don't turn on `ENFORCE` for an application that a website also uses.

## Build your own screen

`PayriffPaymentView` is built from two public parts that you can use on a screen of your own: `PayriffCardForm` and `PayriffCardPaymentLauncher`. Show the order's amount with [`Payriff.retrieveOrder`](#order-details).

```xml
<com.payriff.android.PayriffCardForm
    android:id="@+id/cardForm"
    android:layout_width="match_parent"
    android:layout_height="wrap_content" />
```

```kotlin
class CheckoutActivity : ComponentActivity() {

    // Create it while the activity is created, not in a click handler. The lambda receives a result that arrives
    // after the activity was recreated during 3-D Secure.
    private val cardPayment = PayriffCardPaymentLauncher(this) { result -> handle(result) }

    private fun onPayClicked(order: OrderFromBackend) {
        val form = findViewById<PayriffCardForm>(R.id.cardForm)
        cardPayment.confirm(form, order.orderId, order.clientSecret) { result -> handle(result) }
    }
}
```

`confirm` validates the form (an invalid form returns `Failed(VALIDATION_FAILED)` with `error.fields` and sends nothing), checks that the order is payable by card, encrypts the card, sends it, runs the bank's 3-D Secure step in its sheet and polls the status. There is also a suspending `confirm(form, orderId, clientSecret): PayriffResult`. In Compose, host the form with `AndroidView(factory = { PayriffCardForm(it) })` and create the launcher in the activity. From a fragment, use `PayriffCardPaymentLauncher(fragment, fragment)` while the fragment is created.

From Java:

```java
// Activity: create the launcher while the activity is created
PayriffCardPaymentLauncher cardPayment = new PayriffCardPaymentLauncher(this, result -> handle(result));

cardPayment.confirm(cardForm, orderId, clientSecret, result -> {
    if (result.isSuccess()) {
        String paidOrderId = result.getPayment().getOrderId();
    }
});
```

### The card form

`PayriffCardForm` is a plain `View` with the cardholder name, the card number, expiry (`MM / YY`) and CVV. By default it looks like the card form of Payriff's hosted payment page: the "Card holder" field first, then one "Card information" box with the card number on top and expiry | CVC below it, and one error line under each. `showHolder = false` hides the cardholder name. See [Customise the card form](#customise-the-card-form) to change its look.

- **Validation** (the same rules as Payriff.js, the web SDK): Visa, Mastercard and mada, at most 16 digits (typing stops there), the Luhn check, an expiry that is not in the past and at most 20 years ahead, a 3-digit CVV, and a cardholder name of at most 50 characters without control characters or `<` `>`. Errors appear at the right time: definite errors at once, "incomplete" after leaving the field, "required" after a payment attempt.
- **Brand mark**: the number field shows the Visa or Mastercard mark as soon as the first digits identify the brand, and a neutral card outline before that. mada, Saudi Arabia's debit network, is recognised once its whole 6- or 8-digit BIN is typed, so a card that is also Visa or Mastercard shows that mark first and then mada (`PayriffCardBrand.MADA` in `onChangeListener`).
- **Cardholder name**: always upper case, with the locale-independent mapping (`i` → `I`), like the name printed on the card.
- **Options**: `showHolder` (on by default, as on the hosted page; with `false` the field is hidden and the name is sent as `Unknown`, as on the web), `autoAdvance` (number → expiry → CVV, on by default), `language` and `style`. The default colours follow the system light or dark theme.
- **Events**: `onChangeListener` receives `field`, `isValid`, `isEmpty`, `error`, `brand` and `isComplete`; never the typed values. `isComplete`, `clear()` and `focus(field)` are available too.
- **Security**: numeric keyboards; suggestions, autocorrection and keyboard learning off; the CVV is masked; copy and cut are blocked on the number and CVV (paste into the number works); autofill is offered only for number, expiry and name. The form never saves what was typed in the instance state, clears it after a final result and when it leaves the window, and sets `FLAG_SECURE` on its window while attached.

The form is locked while a payment confirmed with it runs (`isProcessing`).

### Customise the card form

Set `style` to a `PayriffCardFormStyle`, on a `PayriffCardForm` or through `PayriffPaymentViewStyle.formStyle`. Every property is optional; what you leave out keeps Payriff's default:

```kotlin
cardForm.style = PayriffCardFormStyle(
    cornerRadius = 16f,                                   // dp
    borderColor = getColor(R.color.form_border),
    focusedBorderColor = getColor(R.color.brand),
    labelTextStyle = PayriffTextStyle(size = 13f, weight = PayriffTextStyle.BOLD),
    holderLabel = "Name on card",
)
```

| Property | Default |
|---|---|
| `layout` | `GROUPED`: the cardholder name, then one card box. `STACKED`: every field separate, with its own label and error. |
| `labelTextStyle` | 14 sp semibold, `#34363A` (`#E1E4E8` in the dark theme); a `PayriffTextStyle` you set is merged over it |
| `inputTextStyle` | 14 sp regular, `#4D4F54` (`#8E8E93` in the dark theme), merged like the labels; the placeholders take its size |
| `placeholderColor` | `#76787F` (`#5F6167` in the dark theme) |
| `errorTextStyle` | 13 sp regular, in `errorColor`, merged like the labels |
| `showLabels`, `holderLabel`, `cardLabel` | `true`; `null` uses the form's language ("Card holder", "Card information"). Without labels, accessibility services still read each field's label. |
| `fieldBackgroundColor` | transparent: the fields show the background behind the form |
| `borderColor` | `#ECEEF0` (`#3F4145` in the dark theme) |
| `focusedBorderColor` | Payriff's brand colour `#4DBDC6` |
| `errorColor` | `#EC4D3D` (`#EC5545` in the dark theme) |
| `borderWidth`, `cornerRadius` | 1 and 12 dp |
| `holderHeight`, `rowHeight` | 46 and 40 dp, outline included; larger text makes them taller. The card box with its two rows is 79 dp tall. |
| `horizontalPadding`, `labelSpacing`, `sectionSpacing` | 14, 10 and 16 dp |
| `cornerSmoothing` | `null`: the payment view's `cornerSmoothing` inside it, else 0 (circular corners); up to 1 |
| `brandMarkBorderColor` | `null`: the payment view's `badgeBorderColor` inside it when set, else `#D1D1D6` |

`PayriffTextStyle` has `size` (sp), `weight`, `color` and `typeface`, all optional. It is merged over the default of the text it styles: what you leave out keeps the default, so `labelTextStyle = PayriffTextStyle(color = …)` keeps 14 sp semibold. From Java, pass `null` for what you leave out: `new PayriffTextStyle(null, null, color)`. A section's outline turns `errorColor` while it shows an error, and `focusedBorderColor` while one of its fields has the focus. Colours you set are used in both themes. Changing `style` keeps what the customer typed. From Java, use `new PayriffCardFormStyle.Builder()…build()`.

## Order details

`Payriff.retrieveOrder(orderId, clientSecret)` loads the order through the Client API, for example to show its amount next to your own form (the payment view loads it itself):

```kotlin
val order: PayriffClientOrder = Payriff.retrieveOrder(orderId, clientSecret)
// order.amount, order.currency, order.description, order.merchantName, order.status, order.isPayableByCard
```

It is a `suspend` function that throws `PayriffError` (15 s timeout; HTTP 429 is retried after 1 s, 2 s and 4 s). The order id is trimmed and sent as one percent-encoded path segment; a blank id or a malformed client secret fails with `INVALID_ORDER`. Java callers use `Payriff.retrieveOrder(orderId, clientSecret, PayriffCallback)`, which calls back on the main thread and returns a `PayriffCancellable`.

`confirm` loads the order itself as well and fails with `ORDER_NOT_PAYABLE` unless its status is `CREATED` or `PENDING` and `CARD` is one of its payment methods.

## Handling the result

| Variant | Payload | When |
|---|---|---|
| `Success` | `payment` | Status `APPROVED` or `PREAUTH_APPROVED`. The only paid outcome. |
| `Declined` | `payment` | Status `DECLINED` |
| `Cancelled` | `payment`, `reason` | `CANCELED` or `EXPIRED` (also `PREAUTH_EXPIRED`). `USER_CLOSED` only from `PayriffGooglePayButton`, when the Google Pay sheet was closed without paying. |
| `Pending` | `payment`, `reason` | `NOT_FINAL`: the status was not final when polling ended (120 s), or the customer closed the 3-D Secure sheet. `UNEXPECTED_STATUS`: a final status such as `REFUNDED`. Verify on your backend. |
| `Failed` | `error` | The payment could not start or run: see [Errors](#errors) |

Once the card was sent, closing the 3-D Secure sheet asks for confirmation and checks the status once. It returns that status when it is final, and `Pending(NOT_FINAL)` otherwise, never `Cancelled`: the card was already submitted.

`PayriffPayment` carries `orderId`, `status` (`PayriffPaymentStatus`), `rawStatus` (Payriff's exact string), and `amount` and `currency` from the last status answer. `transactionId` is part of the result shape shared with the other Payriff SDKs and is `null` in the card flow.

Every result has `isSuccess`, `payment` (`null` for `Failed`) and `error` (non-null only for `Failed`), and serializes to a JSON shape shared with the other Payriff SDKs. Every key is present, and unknown values are `null`:

```kotlin
result.toJson()
// {"type":"success","payment":{"orderId":"o1","status":"APPROVED","rawStatus":"APPROVED","amount":10.5,"currency":"AZN","transactionId":null}}
// {"type":"pending","reason":"notFinal","payment":{"orderId":"o1","status":"PENDING","rawStatus":"PENDING","amount":null,"currency":null,"transactionId":null}}
// {"type":"failed","error":{"code":"PAYMENT_FAILED","message":"Insufficient funds","isRetryable":true,"httpStatus":402,"payriffCode":"15002","supportTicket":null}}
```

Exactly one result is delivered per confirm, also after rotation or process death during 3-D Secure.

## Fulfil on your server

The result the SDK returns is for your app's UI only. It is worked out on the customer's device, where the device owner can tamper with it, so it must never be the reason your backend ships goods or credits an account.

- **Fulfil only after your backend has confirmed the order itself**: with `GET /api/v3/orders/{orderId}` and the secret key, or when Payriff's callback reaches your `callbackUrl`. Never trust a callback's content on its own: on every callback, re-fetch the order.
- **Check the order against your own record**: the `orderId` must be an order your backend created for this cart, and `amount` and `currency` must match it.
- **`Pending` is not proof that nothing was paid.** Before you let the customer pay the same cart again, reconcile it on your backend.
- **Treat ids from the app as untrusted input**: encode them in your URLs and check that the order belongs to the signed-in customer.

## Errors

`PayriffError` has `code`, `message`, `isRetryable`, `httpStatus`, `payriffCode` (Payriff's envelope code), `supportTicket` (parsed from Payriff's message), `isFatal` and `fields`.

`isFatal` means "this order can no longer be paid from the app": create a new order (and a new `clientSecret`) before trying again.

| `code` | When | Retryable | Fatal |
|---|---|---|---|
| `VALIDATION_FAILED` | The form is not filled in correctly. `error.fields` lists each field and its error; no request was made. | no | no |
| `ORDER_NOT_PAYABLE` | The order's status is not `CREATED` or `PENDING`, `CARD` is not one of its payment methods, or Payriff answered HTTP 400 | no | no |
| `INVALID_REQUEST` | Payriff rejected the request format (HTTP 400, code `15400`): an integration bug | no | no |
| `PAYMENT_FAILED` | Payriff did not accept the payment; carries Payriff's message | yes: the customer may try again | no |
| `SESSION_EXPIRED` | HTTP 404: the order does not exist, or its client secret is wrong or expired | no | yes |
| `UNAUTHORIZED` | HTTP 401: the publishable key is wrong or revoked, or your package name is not in its Allowed app IDs | no | yes |
| `RATE_LIMITED` | HTTP 429, after 3 retries (1 s, 2 s, 4 s) | no | yes |
| `UNEXPECTED_RESPONSE` | Payriff answered with a next step the SDK cannot run, and the status was not final | no | no |
| `WALLET_FAILED` | Google Pay reported an error (the message names its status code), returned no payment token or could not be shown. Nothing was charged; the order may still be paid by card. | no | no |
| `DEVICE_COMPROMISED` | The device looks rooted or tampered with, a hooking framework is loaded, or the check could not complete (see [Platform notes](#platform-notes)); or Payriff refused the device's attestation (HTTP 403, code `14030`, see [Device attestation](#device-attestation)). The same order can be paid on another device | no | no |
| `NETWORK_ERROR` | No HTTP response: offline, DNS, TLS, timeout or a pinning failure (a `/pay` was already retried once, but a pinning failure is never retried) | yes | no |
| `NOT_CONFIGURED` | `Payriff.configure` was never called | no | no |
| `INVALID_CONFIG` | `publishableKey` is missing or not a publishable key | no | no |
| `INVALID_ORDER` | A blank `orderId`, or a `clientSecret` that is not a `pr_cs_…` value | no | no |
| `PAYMENT_IN_PROGRESS` | Another card or Google Pay payment of this SDK is running | no | no |
| `PRESENTATION_FAILED` | The 3-D Secure sheet cannot be shown, for example Android System WebView is missing | no | no |
| `UNKNOWN` | Anything else, for example a card that could not be encrypted on this device | never | no |

`API_ERROR` is part of the error codes shared with the other Payriff SDKs; the card flow does not return it.

## Helpers

| Helper | Android |
|---|---|
| SDK version | `Payriff.version` (also the constant `Payriff.VERSION`) |
| A card or Google Pay payment is running | `Payriff.isPaymentInProgress` |
| The device looks compromised | `Payriff.isDeviceCompromised(context)` |
| The device can run the SDK's payments | `Payriff.isSupported`: always `true` on Android, because the SDK needs Android 7.0 (API 24) |
| API base URL | `PayriffConfig.apiBaseUrl`, the host of its `region` and `environment`, for example `https://api.gccpay.sa` |
| Status parser | `PayriffPaymentStatus.fromRaw(raw)` (aliases such as `PAID` give `APPROVED`) |
| Result helpers | `result.isSuccess`, `result.payment`, `result.error` |
| Result JSON | `result.toJson()` |

## Logging

Logging is off by default. With `enableLogging = true` the SDK writes lines such as `[Payriff] [INFO] …` (levels `DEBUG`, `INFO`, `WARNING`, `ERROR`) to Logcat (tag `Payriff`) and to a listener:

```kotlin
PayriffLogger.listener = PayriffLogListener { entry ->
    console.append(entry.formatted) // "[Payriff] [LEVEL] message"
    // entry.level, entry.message, entry.timestampMillis (epoch milliseconds)
}
```

In debuggable apps, each Client API call also logs its request and response as pretty-printed JSON at `DEBUG` level. Release builds never log them.

Privacy rules:

- Card data is never logged. Keys, client secrets, the encrypted card, the wrapped key and 3-D Secure form values appear as `***(<length>)`, the publishable key as `pr_pk_live_***(<length>)`, and card numbers in a response as their last 4 digits.
- Device attestation adds only the lines `Device attestation: not requested`, `Device attestation: Play Integrity token ready` and `Device attestation failed: <reason>`, and a warning when Payriff answers that attestation is required (code `14032`). The order's challenge appears as `***(<length>)` and the `X-Integrity-Token` header as `<redacted>`; the token itself is never logged.
- URLs never show their user info (`user:password@`), query or fragment. The path is kept only for Payriff's API hosts (`api.payriff.com`, `sb-api.payriff.com`, `api.gccpay.sa`), with every segment of 16 or more characters shortened to its first and last 4 characters (`/api/v3/client/orders/7c9e…0ae7/pay`). Any other host, such as a bank's 3-D Secure page, appears as `https://host[:port]` only, and a URL with any other scheme only as `<scheme>:…`, so a `tel:` number or a `mailto:` address never reaches the logs. The same rule applies to every line, the HTTP details and the URLs inside logged bodies included.
- The SDK never reads the content of the bank's pages.

## Platform notes

- **The 3-D Secure sheet** is a translucent activity owned by the SDK: about 94% of the screen height, up to 640 dp wide on tablets, following the system light or dark theme. Its header shows a drag handle, the title ("Payment" in the payment language) and a close button; there is no address, padlock or progress bar. A native loader covers the page until it first appears, and later page loads show a small spinner in the header. The bank page cannot be zoomed, has no overscroll effect or scrollbars, and is inset 16 dp from the sides and 12 dp from the top and bottom on a white backdrop. The 3DS Method step runs in invisible WebViews under the loader.
- **Closing.** The close (✕) button, the back gesture, a tap on the dimmed area and dragging the header down all ask the customer to confirm, then check the status once. While the SDK is checking the payment ("Checking payment…"), the ✕ is disabled and dimmed.
- **Rotation and theme changes** do not reload the bank page.
- **Process death.** If Android recreates your process while the 3-D Secure sheet is open, the sheet checks the status once and returns the result to the launcher of the recreated activity (its `onRestoredResult` callback), or to the payment view with the same id. The sheet keeps only the order id and its client secret; card data is never saved. This is why `Payriff.configure` belongs in `Application.onCreate`.
- **Bank apps.** Links to other apps on a bank page (`intent:` URLs, bank schemes) are opened with hardened intents: browsable only, no explicit component or selector, and no URI permission grants. Links with `file:` or `content:` data, and links longer than 64 KB, are refused; an `intent:` fallback loads only over https. A malformed link or a refused launch is logged and ignored; it never crashes your app.
- **One payment at a time.** A confirm or a Google Pay tap while another card or Google Pay payment runs returns `Failed(PAYMENT_IN_PROGRESS)`.
- **Screen protection.** The form's window (while it is attached), the 3-D Secure sheet and its close confirmation use `FLAG_SECURE`: screenshots, screen recordings, screen sharing and the recents thumbnail show nothing of them. On Android 14 and newer the bank page is also marked as sensitive for accessibility, so only accessibility tools such as TalkBack can read it. For QA screenshots, a debuggable build can turn both off with `PayriffConfig(allowScreenCaptureInDebug = true)`; release builds always protect them. Session-replay and screenshot tools that run inside your own app are not stopped by `FLAG_SECURE`: exclude the card form from them.
- **App identity.** Every Client API request carries your package name as `X-Client-App-Id`, and never `Origin` or `Authorization`. When your publishable key has Allowed app IDs, Payriff accepts it only from those package names (see [Device attestation](#device-attestation)). Every Client API request also carries `X-Payriff-Sdk: k.<version>`, for example `k.1.2.0`: the SDK's platform and version, nothing else.
- **Start-up provider.** The SDK's manifest adds a small content provider (`com.payriff.android.internal.PayriffInitProvider`). When your process starts, it records your package name and whether the app is debuggable, so `Payriff.retrieveOrder` works without a `Context`. It is not exported, stores nothing and does no I/O. If you remove it from your merged manifest (`tools:node="remove"`), the SDK learns this at the first card payment instead and, until then, treats the app as a release build.
- **Security.** The 3-D Secure activity is not exported, never injects JavaScript, does not change the user agent, never proceeds on TLS errors, blocks plain-http pages, and keeps third-party cookies on only for its own WebViews (3-D Secure needs them).
- **Certificate pinning.** Every Client API call (order, pay, the 3-D Secure step, status) to `api.payriff.com`, `sb-api.payriff.com` and `api.gccpay.sa` is pinned: the SDK keeps Android's normal TLS validation and also requires a pinned CA key in the validated chain (Sectigo for `*.payriff.com`, Google Trust Services' GTS Root R1 and R4 for `*.gccpay.sa`, plus backup roots of other major CAs). A proxy's or a mis-issued certificate is refused with a non-retryable `NETWORK_ERROR` ("Payriff's server certificate could not be verified."), and nothing is sent. The pins are CA keys, not the leaf, so the yearly certificate renewal keeps working, and there is no switch to turn pinning off. The 3-D Secure WebViews load the banks' own pages and are **not** pinned.
- **Device integrity.** Before a card payment, and again just before the card is encrypted, the SDK checks for a rooted or tampered device and a loaded hooking framework: an `su` binary, Magisk/KernelSU/APatch files, an installed root-manager app, Xposed/LSPosed, Frida, or a debugger attached to a release build. On a match it refuses the payment with `DEVICE_COMPROMISED` ("Card payments are not available on this device."); `PayriffPaymentView` then shows "Card payments aren't available on this device for security reasons", keeps Pay disabled and does not load the order. Call `Payriff.isDeviceCompromised(context)` to check yourself, for example to offer another method. The check fails closed: if it cannot complete (one of its probes throws), the device counts as compromised with the signal `check failed`, so breaking the check does not skip it, and `isDeviceCompromised` returns `true`. The checks are local and best-effort: they stop the common tools, not a determined attacker. For development on a rooted or hooked test device, a debug build can set `PayriffConfig(allowCompromisedDevices = true)`, which only logs a warning naming the matched signals, `check failed` included. The opt-out works only while the app is debuggable (`ApplicationInfo.FLAG_DEBUGGABLE`): a release build ignores it, logs a warning that it is ignored outside debug builds, and refuses the payment as by default, so leaving it on cannot reach production. Emulators, `test-keys` builds and custom ROMs are not treated as compromised on their own.
- **3-D Secure website data.** When a payment that showed 3-D Secure pages ends, the SDK removes what those pages left: the cookies of the hosts they loaded — expired for `Path=/` and for every path prefix of each page's URL, with and without the `/` that follows it in the path (`/acs`, `/acs/`, `/acs/challenge`), as the Flutter SDK does, for the host and its parent domains, with `; Secure` added for https pages (so `__Secure-`/`__Host-` cookies go too) — the storage that `WebStorage.deleteOrigin` clears for those hosts, and the WebView HTTP cache. Android keeps WebView data per app, so your own WebViews lose the same data for those hosts too, and the HTTP cache is cleared for the whole app.

## Known limitations

These are documented platform limits, not bugs.

| Limitation | Consequence or mitigation |
|---|---|
| The sandbox host of region `AZ` (`https://sb-api.payriff.com`) is provisional. | It is one constant in the SDK; it changes if Payriff confirms another host. |
| Region `KSA` has no sandbox. | `SANDBOX` with `region = KSA` goes to production (`https://api.gccpay.sa`) and charges real cards; `configure` logs a warning. |
| The renderer-crash callback (`onRenderProcessGone`) exists only on Android 8.0 (API 26) and newer. | On API 24 and 25 a WebView renderer crash during 3-D Secure ends the app process. The process-death restore then applies: one status check. |

## Example app

The `sample` module (application id `com.payriff.example.android`) has one screen, like the iOS and Flutter examples:

- `orderId` and `clientSecret` fields, and **Paste**, which reads the JSON `{"orderId", "clientSecret"}` from the clipboard, or the two values separated by white space.
- **Pay in page**, **Pay in bottom sheet** and **Pay in popup** show the SDK's `PayriffPaymentView` for that order: on a screen of its own under a back button (`PaymentActivity`), in a `BottomSheetDialogFragment` sized to its content (`PaymentSheetFragment`) or in a `DialogFragment` (`PaymentPopupFragment`). 3-D Secure opens in the SDK's sheet. Each closes with the view's first result; while a payment runs, back and the other ways to close it do nothing.
- The outcome opens in a result dialog: a large icon and title ("Payment successful", "Payment declined", "Payment pending", "Payment cancelled" or "Payment failed"), the amount, the order id, the status and the result JSON. Any result but a failure clears the fields: an order can be paid once.

The example holds no secret key and creates no orders: your server creates the order with its secret key (`POST /api/v3/orders`) and returns `orderId` and `clientSecret`. If your publishable key has Allowed app IDs in Payriff's dashboard, add `com.payriff.example.android` to them. The publishable key, the environment and the region come from `local.properties` in the repository root, which is git-ignored (start from `local.properties.example`), and are compiled into the debug build only; without a key the screen says how to add one:

```properties
payriff.publishableKey=
# SANDBOX or PRODUCTION
payriff.environment=SANDBOX
# AZ or KSA (the 1.1 value SA still means KSA). KSA has no sandbox: with KSA, SANDBOX payments go to production and charge real cards.
payriff.region=AZ
# true: Google Pay in the payment view (PayriffConfig.googlePay)
payriff.googlePay=false
# Optional: your Google merchant ID from the Google Pay & Wallet Console
payriff.googlePayMerchantId=
# Payriff's gateway merchant ID, needed when the orders have no googlePay object
payriff.googlePayGatewayMerchantId=
```

With `payriff.googlePay=true` the payment view also offers [Google Pay](#google-pay). The Payriff sandbox has no wallets, so try it with `PRODUCTION` orders (with `payriff.googlePayGatewayMerchantId` set when they have no `googlePay` object), on a device with Google Pay set up, and with real cards. Google Pay in production needs production access for `com.payriff.example.android` (or your own application id) in the [Google Pay & Wallet Console](https://pay.google.com/business/console), with the integration type **Gateway**.

SDK logging is on, so the SDK's lines appear in Logcat (tag `Payriff`). The example keeps the SDK's security defaults: its connections to Payriff are pinned, so a proxy such as Charles or Burp makes them fail, and on a rooted device, or with Frida or Xposed loaded, the payment view says that card payments aren't available on this device. To pay from such a test device anyway, add `allowCompromisedDevices = true` to `ExampleSettings.config` for that run of the debug build; a release build ignores it.

```bash
./gradlew :sample:installDebug
```

## Troubleshooting

| Symptom | What to check |
|---|---|
| `Failed(NOT_CONFIGURED)` | Call `Payriff.configure` in `Application.onCreate`. |
| `Failed(INVALID_CONFIG)` | Set `publishableKey` to your publishable key (`pr_pk_live_…`), never the secret key. |
| `Failed(UNAUTHORIZED)` | The publishable key does not belong to the selected region and environment, was revoked, or your package name is missing from its Allowed app IDs in Payriff's dashboard. |
| `Failed(SESSION_EXPIRED)` | The order does not exist in this region and environment, or its `clientSecret` is wrong or expired. Create a new order. |
| `Failed(ORDER_NOT_PAYABLE)` | The order was already paid, cancelled or expired, or card payments are not enabled for it. |
| `Failed(VALIDATION_FAILED)` | The form shows what to fix under each field; `error.fields` lists the same. |
| `Failed(PRESENTATION_FAILED)` | The payment view is not shown in a `ComponentActivity` (for example an `AppCompatActivity`) or in one of its fragments or dialogs, or Android System WebView is missing or disabled. |
| Pay stays disabled in the payment view | The order is still loading, cannot be paid by card or did not load (the error line under the button says why), the card form is not complete yet, or the device failed the integrity check (see the next row). |
| `Failed(DEVICE_COMPROMISED)`, or Pay disabled with "Card payments aren't available on this device" | The device looks rooted, a hooking framework (Frida, Xposed) is loaded, or the check could not complete. With `enableLogging = true` a warning names the signals, for example `Magisk` or `check failed`. For development on such a device, set `PayriffConfig(allowCompromisedDevices = true)` in a debug build. A release build ignores it and logs that `allowCompromisedDevices` is ignored outside debug builds. |
| `Failed(NETWORK_ERROR)` with "Payriff's server certificate could not be verified" | A debugging proxy (or a device with an injected CA) is intercepting TLS. Certificate pinning refuses it; remove the proxy. Debug builds log requests and responses, so you do not need to proxy to see the traffic. |
| `Pending(NOT_FINAL)` | The status was not final in time, or the customer closed the 3-D Secure sheet. Confirm it on your backend; Payriff's callback will arrive there. |
| The Google Pay button does not appear | With `enableLogging = true`, the debug line `Google Pay offered: false (…)` names the first missing condition: `PayriffConfig.googlePay` is not set, `no gatewayMerchantId` (neither the order nor `PayriffGooglePayConfig.gatewayMerchantId` has one), the order's status, amount or currency (the sandbox has no wallets), the device failed the integrity check, `isReadyToPay` is false (Google Pay is not available on the device, for example without Google Play services), or `the device check did not answer in time` (`isReadyToPay` answered more than 1 s after the order arrived). |
| `Failed(WALLET_FAILED)` with `Google Pay failed (status 10).` | Google Pay refused the request as a developer error. Check that the app has production access in the Google Pay & Wallet Console and that `merchantId` belongs to it; Logcat shows Google's reason under the tag `WalletMerchantError`. |
| Screenshots or screen recordings of the form are black | That is the screen protection (`FLAG_SECURE`). For QA in a debug build, set `allowScreenCaptureInDebug = true`. |
| `IllegalStateException: LifecycleOwner … is attempting to register while current state is RESUMED` | Create `PayriffCardPaymentLauncher` while the activity or fragment is created, not in a click handler. |
| The result never arrives after rotating or leaving the app | Create the launcher while the activity is created and pass an `onRestoredResult` callback to it. For the payment view: give it an id and set `onResultListener` while the activity is created. |
| The sheet shows "The page couldn't be loaded" | A network or TLS error on the bank page. "Try again" reloads it; check connectivity and that Android System WebView is up to date. |

## Support

- Documentation: [docs.payriff.com](https://docs.payriff.com)
- Issues: [github.com/PayRiff/payriff-android/issues](https://github.com/PayRiff/payriff-android/issues)
- Security: see [SECURITY.md](SECURITY.md). Report vulnerabilities privately, never in a public issue.

## License

The Payriff SDK License, the same terms as Payriff.js: you may include the SDK
unmodified in your app to accept payments through Payriff. See
[LICENSE](LICENSE) for the full text.

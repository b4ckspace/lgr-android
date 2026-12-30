// SPDX-FileCopyrightText: 2026 Andreas Uhsemann
// SPDX-License-Identifier: Apache-2.0

package de.backspace.lgr.viewmodel

import android.app.Application
import android.content.Context
import androidx.compose.runtime.*
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.backspace.lgr.data.api.ApiClient
import de.backspace.lgr.data.model.*
import de.backspace.lgr.data.repository.LgrRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val Context.appDataStore: DataStore<Preferences> by preferencesDataStore(name = "lgr_settings")
private val FILTERS_EXPANDED_KEY = booleanPreferencesKey("filters_expanded")

data class UiState<T>(
    val data: T? = null,
    val isLoading: Boolean = false,
    val error: String? = null
)

enum class ScanResult { FOUND_NEW, FOUND_EXISTING, DUPLICATE, NOT_FOUND }

enum class VerifyPhase { LOCATION, CONTENT }

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("lgr_prefs", Context.MODE_PRIVATE)
    private val repo = LgrRepository()

    var serverUrl by mutableStateOf(prefs.getString("server_url", "") ?: "")
        private set

    var auth by mutableStateOf(UiState<AuthStatus>())
    // True only at startup while a restored session is being validated, so the UI can show a
    // loading screen instead of briefly flashing the login screen.
    var initialAuthInProgress by mutableStateOf(false)
        private set

    // A single, app-wide fullscreen toggle shared by every screen that offers it (the list tabs and
    // the Barcode Detail page). When on, that screen hides its header/search bar plus the app top bar
    // and bottom navigation so the content fills the whole screen. Turned on via the fullscreen (⛶)
    // action and off via the exit FAB or the back button. Because it is shared and persists, enabling
    // it on a list keeps it active when drilling into a barcode (and back again); it only takes
    // visible effect on screens that support it, so other sub-pages still show their normal chrome.
    var fullscreen by mutableStateOf(false)

    var items by mutableStateOf(UiState<List<Item>>())
    var itemsNextPage by mutableStateOf<String?>(null)
    var itemsCount by mutableStateOf<Int?>(null)
        private set
    var barcodes by mutableStateOf(UiState<List<Barcode>>())
    var barcodesNextPage by mutableStateOf<String?>(null)
    var barcodesCount by mutableStateOf<Int?>(null)
        private set
    var persons by mutableStateOf(UiState<List<Person>>())
    var personsNextPage by mutableStateOf<String?>(null)
    var personsCount by mutableStateOf<Int?>(null)
        private set
    var loans by mutableStateOf(UiState<List<Loan>>())
    var loansNextPage by mutableStateOf<String?>(null)
    var loansCount by mutableStateOf<Int?>(null)
        private set
    var loansStatusFilter by mutableStateOf("taken")
    var myLoans by mutableStateOf(UiState<List<Loan>>())
    var myLoansNextPage by mutableStateOf<String?>(null)
    var myLoansCount by mutableStateOf<Int?>(null)
        private set
    var myLoansStatusFilter by mutableStateOf("taken")
    private var loansNeedRefresh = true
    private var myLoansNeedRefresh = true
    var loansGeneration by mutableStateOf(0)
        private set
    var myLoansGeneration by mutableStateOf(0)
        private set

    // Saved list scroll positions (first visible item index + pixel offset) so each list
    // keeps its position when the user switches tabs via the footer.
    var itemsScrollIndex = 0
    var itemsScrollOffset = 0
    var barcodesScrollIndex = 0
    var barcodesScrollOffset = 0
    var personsScrollIndex = 0
    var personsScrollOffset = 0
    var loansScrollIndex = 0
    var loansScrollOffset = 0
    var myLoansScrollIndex = 0
    var myLoansScrollOffset = 0
    var tags by mutableStateOf(UiState<List<Tag>>())

    var selectedBarcodes by mutableStateOf<Set<String>>(emptySet())
    var selectedBarcodeDetails by mutableStateOf<Map<String, Barcode>>(emptyMap())
        private set
    var loanState by mutableStateOf(UiState<LoanResponse>())
    var loanConflictMessage by mutableStateOf<String?>(null)
        private set
    // Borrower for a new loan (privileged users only); defaults to the current user when unset.
    var loanForPersonQuery by mutableStateOf("")
    var loanForSelectedPerson by mutableStateOf<Person?>(null)
    // Whether the most recently created loan was for someone other than the current user.
    var lastLoanForOther = false
        private set
    var currentLoan by mutableStateOf<Loan?>(null)
        private set
    var currentLoanIsMyLoan by mutableStateOf(false)
        private set
    // Looking up the active loan for a barcode (from the Barcode Detail "Loan" link).
    var loanLookupState by mutableStateOf(UiState<Unit>())
        private set
    var loanListContext by mutableStateOf<List<Loan>?>(null)
        private set
    var loanListIndex by mutableStateOf(0)
        private set
    private var loanListFromMyLoans = false
    // Which list (Loans vs My Loans) the current loan detail was opened from. Drives the
    // footer highlight and per-tab loan-detail restoration.
    var currentLoanOriginMyLoans by mutableStateOf(false)
        private set
    // Per-tab snapshots of the open loan detail, so switching tabs returns to each tab's
    // own loan detail instead of the list.
    private var loansTabLoan: Loan? = null
    private var loansTabContext: List<Loan>? = null
    private var loansTabIndex = 0
    private var myLoansTabLoan: Loan? = null
    private var myLoansTabContext: List<Loan>? = null
    private var myLoansTabIndex = 0
    var returnLoanState by mutableStateOf(UiState<Loan>())
        private set
    var deleteBarcodeState by mutableStateOf(UiState<Unit>())
        private set
    var currentItem by mutableStateOf<Item?>(null)
        private set
    var itemBarcodes by mutableStateOf(UiState<List<Barcode>>())
        private set
    // Barcodes already fetched per item name, so swiping between items in Item Detail
    // does not re-fetch. Pull-to-refresh forces a reload and refreshes this entry.
    private val itemBarcodesCache = mutableMapOf<String, List<Barcode>>()
    var deleteItemState by mutableStateOf(UiState<Unit>())
        private set
    var itemListContext by mutableStateOf<List<Item>?>(null)
        private set
    var itemListIndex by mutableStateOf(0)
        private set
    var scannedBarcode by mutableStateOf(UiState<Barcode>())
    var barcodeJustCreated by mutableStateOf(false)
        private set
    var scannedChildCodes by mutableStateOf<Set<String>>(emptySet())
        private set
    var newScannedBarcodes by mutableStateOf<List<Barcode>>(emptyList())
        private set
    var contentScanActive by mutableStateOf(false)
        private set
    var addContentScanActive by mutableStateOf(false)
        private set
    // True when a content verify continues on top of an already-scanned list, so the camera
    // can show "Scan additional content" instead of "Scan all content".
    var contentScanAdditive by mutableStateOf(false)
        private set
    var saveContentState by mutableStateOf(UiState<Unit>())
        private set
    var contentScanDoneTrigger by mutableStateOf(0)
        private set
    var childLoanInfos by mutableStateOf<Map<String, LoanInfo>>(emptyMap())
        private set
    // Codes whose default content-save fate (keep matched / drop missing / add new) the user has
    // flipped in the Barcode Detail verify adjust mode. See isContentChildKept().
    var contentFateOverrides by mutableStateOf<Set<String>>(emptySet())
        private set
    var barcodesSearch by mutableStateOf("")
        private set
    var barcodesNoParentFilter by mutableStateOf(false)
        private set
    var selectedOwners by mutableStateOf<List<Person>>(emptyList())
        private set
    var ownerSearchQuery by mutableStateOf("")
        private set
    var ownerSuggestions by mutableStateOf<List<Person>>(emptyList())
        private set
    var filtersExpanded by mutableStateOf(false)
        private set
    private var ownerSearchJob: Job? = null
    private var barcodesReturnFromDetail = false
    private var barcodesNeedRefresh = true
    var barcodesGeneration by mutableStateOf(0)
        private set
    var itemsNoBarcodeFilter by mutableStateOf(false)
        private set
    private var itemsNeedRefresh = true
    var itemsSearch by mutableStateOf("")
        private set
    var itemsGeneration by mutableStateOf(0)
        private set
    private var personsNeedRefresh = true
    var personsSearch by mutableStateOf("")
        private set
    var personsGeneration by mutableStateOf(0)
        private set
    var barcodeListContext by mutableStateOf<List<Barcode>?>(null)
        private set
    var barcodeListIndex by mutableStateOf(0)
        private set
    var barcodeHistory by mutableStateOf<List<String>>(emptyList())
        private set
    var barcodeForwardHistory by mutableStateOf<List<String>>(emptyList())
        private set
    // Snapshot of an in-progress content/verify scan, kept per barcode code so following a
    // barcode link and coming back via history does not lose the scan session.
    private data class ContentSession(
        val contentActive: Boolean,
        val addActive: Boolean,
        val additive: Boolean,
        val scannedChildCodes: Set<String>,
        val newScannedBarcodes: List<Barcode>
    )
    private val contentSessions = HashMap<String, ContentSession>()
    var pendingNewParent by mutableStateOf<Barcode?>(null)
        private set
    var saveParentState by mutableStateOf(UiState<Unit>())
        private set

    var readonlyMode by mutableStateOf(false)
        private set
    var supportsImages by mutableStateOf(prefs.getBoolean("supports_images", false))
        private set
    var newBarcodePendingImageBytes by mutableStateOf<ByteArray?>(null)
        private set
    var editBarcodePendingImageBytes by mutableStateOf<ByteArray?>(null)
        private set
    var editBarcodeDeleteImage by mutableStateOf(false)
        private set
    var editItemPendingImageBytes by mutableStateOf<ByteArray?>(null)
        private set
    var editItemDeleteImage by mutableStateOf(false)
        private set

    val imageLoader: ImageLoader by lazy {
        ImageLoader.Builder(getApplication())
            .okHttpClient(
                okhttp3.OkHttpClient.Builder()
                    .cookieJar(ApiClient.cookieJar)
                    .build()
            )
            .diskCache(
                DiskCache.Builder()
                    .directory(getApplication<Application>().cacheDir.resolve("image_cache"))
                    .maxSizeBytes(50L * 1024 * 1024)
                    .build()
            )
            .build()
    }

    // Home → Verify is a two-phase camera: first scan picks the location (loaded as the detail
    // barcode with content-verify mode turned on), later scans add its contents.
    var verifyPhase by mutableStateOf(VerifyPhase.LOCATION)
        private set
    var newBarcodeState by mutableStateOf(UiState<Barcode>())
        private set
    var newBarcodeCode by mutableStateOf("")
    var newBarcodeNameQuery by mutableStateOf("")
    var newBarcodeSelectedItem by mutableStateOf<Item?>(null)
    var newBarcodeItemDescription by mutableStateOf("")
    var newBarcodeDescription by mutableStateOf("")
    var newBarcodeParentCode by mutableStateOf("")
    // The barcode-detail screen the New Barcode form was opened from, if any. When set, a created
    // barcode is treated as an in-place link navigation from it (pushed onto barcodeHistory) so
    // back/delete return to that detail with a fresh reload instead of stacking a second route.
    var newBarcodeSourceDetail by mutableStateOf<String?>(null)
        private set
    var newBarcodeOwnerQuery by mutableStateOf("")
    var newBarcodeOwnerUrl by mutableStateOf<String?>(null)
    var newBarcodeSelectedPerson by mutableStateOf<Person?>(null)
    var newBarcodeGenerating by mutableStateOf(false)
        private set

    var editItemNameQuery by mutableStateOf("")
    var editItemDescription by mutableStateOf("")
    var saveItemEditState by mutableStateOf(UiState<Item>())
        private set

    // Person detail / edit / create
    var currentPerson by mutableStateOf<Person?>(null)
        private set
    var personListContext by mutableStateOf<List<Person>?>(null)
    var personListIndex by mutableStateOf(0)
    var deletePersonState by mutableStateOf(UiState<Unit>())
        private set
    var editPersonNickname by mutableStateOf("")
    var editPersonFirstname by mutableStateOf("")
    var editPersonLastname by mutableStateOf("")
    var editPersonEmail by mutableStateOf("")
    var savePersonEditState by mutableStateOf(UiState<Person>())
        private set
    var newPersonNickname by mutableStateOf("")
    var newPersonFirstname by mutableStateOf("")
    var newPersonLastname by mutableStateOf("")
    var newPersonEmail by mutableStateOf("")
    var newPersonState by mutableStateOf(UiState<Person>())
        private set

    var editBarcodeNameQuery by mutableStateOf("")
    var editBarcodeSelectedItem by mutableStateOf<Item?>(null)
    var editBarcodeItemDescription by mutableStateOf("")
    var editBarcodeDescription by mutableStateOf("")
    var editBarcodeOwnerQuery by mutableStateOf("")
    var editBarcodeOwnerUrl by mutableStateOf<String?>(null)
    var editBarcodeSelectedPerson by mutableStateOf<Person?>(null)
    var editBarcodeLocationQuery by mutableStateOf("")
    var saveBarcodeEditState by mutableStateOf(UiState<Barcode>())
        private set

    // Barcode rename (delete-and-recreate, because the code is the primary key).
    var editBarcodeRenameMode by mutableStateOf(false)
        private set
    var editBarcodeNewCode by mutableStateOf("")
    var renameBarcodeState by mutableStateOf(UiState<Barcode>())
        private set

    // Snapshot of the editable fields captured on entry, used to detect whether the user
    // has touched anything other than the code (the rename pencil is only offered as the
    // very first action, while every other field is still untouched).
    private var origEditNameQuery = ""
    private var origEditItemDescription = ""
    private var origEditDescription = ""
    private var origEditOwnerUrl: String? = null
    private var origEditLocation = ""
    val editBarcodeOtherFieldsDirty: Boolean
        get() = editBarcodeNameQuery != origEditNameQuery ||
            editBarcodeItemDescription != origEditItemDescription ||
            editBarcodeDescription != origEditDescription ||
            editBarcodeOwnerUrl != origEditOwnerUrl ||
            editBarcodeLocationQuery != origEditLocation ||
            editBarcodePendingImageBytes != null ||
            editBarcodeDeleteImage

    // True once the user has actually entered a new, different code while in rename mode.
    val editBarcodeCodeChanged: Boolean
        get() = editBarcodeRenameMode &&
            editBarcodeNewCode.lowercase().trim().let { it.isNotBlank() && it != scannedBarcode.data?.code }

    val isAuthenticated get() = auth.data?.authenticated == true
    val username get() = auth.data?.username
    // Staff/superuser may loan on behalf of another person (see the Loan Cart borrower picker).
    val isPrivileged get() = auth.data?.let { it.isStaff || it.isSuperuser } == true

    private var searchJob: Job? = null
    private var childLoanJob: Job? = null
    private val ownerNameCache = mutableMapOf<String, String>()
    private val barcodeNameCache = mutableMapOf<String, String>()
    // Pixel scroll offset per barcode (Barcode Detail uses a non-lazy scrollable Column).
    private val barcodeScrollPositions = mutableMapOf<String, Int>()

    fun saveScrollPosition(code: String, scroll: Int) {
        barcodeScrollPositions[code] = scroll
    }

    fun getScrollPosition(code: String): Int =
        barcodeScrollPositions[code] ?: 0

    suspend fun resolveOwnerName(url: String): String {
        ownerNameCache[url]?.takeIf { it != url }?.let { return it }
        val id = url.trimEnd('/').substringAfterLast('/')
        val rewritten = ApiClient.getPersonUrl(id)
        val name = runCatching { repo.getPersonByUrl(rewritten) }
            .getOrNull()
            ?.let { p ->
                listOf(p.firstname, p.lastname)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                    .ifBlank { p.nickname }
            }
            ?: url
        ownerNameCache[url] = name
        return name
    }

    // Resolve a loan's person (by numeric id) to a display name, for when the loan payload did
    // not already carry person_name.
    suspend fun resolvePersonName(id: Int): String? {
        val url = ApiClient.getPersonUrl(id.toString())
        return runCatching { repo.getPersonByUrl(url) }.getOrNull()?.let { p ->
            listOf(p.firstname, p.lastname).filter { it.isNotBlank() }.joinToString(" ")
                .ifBlank { p.nickname }
        }
    }

    private val personNameByNickCache = mutableMapOf<String, String>()

    // Resolve a person's nickname to a display name (firstname/lastname, falling back to the
    // nickname). Used where the API only carries the nickname, e.g. a barcode's loan info.
    suspend fun resolvePersonNameByNickname(nickname: String): String {
        if (nickname.isBlank()) return nickname
        personNameByNickCache[nickname]?.let { return it }
        val resolved = runCatching { repo.getPersons(search = nickname).results }
            .getOrNull()
            ?.firstOrNull { it.nickname.equals(nickname, ignoreCase = true) }
            ?.let { p ->
                listOf(p.firstname, p.lastname).filter { it.isNotBlank() }.joinToString(" ")
                    .ifBlank { p.nickname }
            }
            ?: nickname
        personNameByNickCache[nickname] = resolved
        return resolved
    }

    suspend fun resolveBarcodeName(code: String): String? {
        barcodeNameCache[code]?.let { return it }
        val name = runCatching { repo.getBarcode(code) }.getOrNull()?.itemName?.takeIf { it.isNotBlank() } ?: return null
        barcodeNameCache[code] = name
        return name
    }

    // Synchronous cache lookup so already-resolved barcode names (e.g. on the Loan Detail
    // page) show instantly when revisiting or swiping, without the produceState null flash.
    fun cachedBarcodeName(code: String): String? = barcodeNameCache[code]

    init {
        // Restore a persisted session before checking auth, so a valid login survives a restart.
        ApiClient.attachCookieStore(prefs)
        if (serverUrl.isNotEmpty()) {
            // While validating a restored session, show a loading screen instead of the login
            // screen so it doesn't flash before auto-login completes.
            initialAuthInProgress = ApiClient.hasSession()
            ApiClient.configure(serverUrl)
            checkAuth()
        }
        viewModelScope.launch {
            application.appDataStore.data
                .catch { emit(emptyPreferences()) }
                .first()[FILTERS_EXPANDED_KEY]?.let { filtersExpanded = it }
        }
    }

    fun applyServerUrl(url: String) {
        serverUrl = url
        prefs.edit().putString("server_url", url).apply()
        ApiClient.reset()
        ApiClient.configure(url)
    }

    fun applySupportsImages(value: Boolean) {
        supportsImages = value
        prefs.edit().putBoolean("supports_images", value).apply()
    }

    fun setNewBarcodePendingImage(bytes: ByteArray?) { newBarcodePendingImageBytes = bytes }
    fun setEditBarcodePendingImage(bytes: ByteArray?) {
        editBarcodePendingImageBytes = bytes
        if (bytes != null) editBarcodeDeleteImage = false
    }
    fun applyEditBarcodeDeleteImage(value: Boolean) { editBarcodeDeleteImage = value }
    fun setEditItemPendingImage(bytes: ByteArray?) {
        editItemPendingImageBytes = bytes
        if (bytes != null) editItemDeleteImage = false
    }
    fun applyEditItemDeleteImage(value: Boolean) { editItemDeleteImage = value }

    fun prepareNewBarcodeAsChild(parentCode: String) {
        clearNewBarcodeState()
        newBarcodeParentCode = parentCode
    }

    // The barcode detail the New Barcode form was opened from (null for Home/FAB).
    fun setNewBarcodeSource(code: String?) {
        newBarcodeSourceDetail = code
    }

    fun clearNewBarcodeState() {
        barcodeJustCreated = false
        newBarcodeState = UiState()
        newBarcodeCode = ""
        newBarcodeGenerating = false
        newBarcodeNameQuery = ""
        newBarcodeSelectedItem = null
        newBarcodeItemDescription = ""
        newBarcodeDescription = ""
        newBarcodeParentCode = ""
        newBarcodeSourceDetail = null
        newBarcodeSelectedPerson = null
        newBarcodePendingImageBytes = null
        clearPendingNewParent()
        val savedDisplay = prefs.getString("last_owner_display", null)
        val savedUrl = prefs.getString("last_owner_url", null)
        if (savedDisplay != null) {
            newBarcodeOwnerQuery = savedDisplay
            newBarcodeOwnerUrl = savedUrl
        } else {
            newBarcodeOwnerQuery = ""
            newBarcodeOwnerUrl = null
            fillOwnerWithCurrentUser()
        }
    }

    fun fillEditOwnerWithCurrentUser() = viewModelScope.launch {
        val uname = username ?: return@launch
        val results = runCatching { repo.getPersons(search = uname, limit = 10) }
            .getOrNull()?.results ?: return@launch
        val person = results.find { it.nickname == uname } ?: results.firstOrNull() ?: return@launch
        val display = listOf(person.firstname, person.lastname)
            .filter { it.isNotBlank() }.joinToString(" ").ifBlank { person.nickname }
        editBarcodeOwnerQuery = display
        editBarcodeOwnerUrl = person.url
        editBarcodeSelectedPerson = person
    }

    fun enterBarcodeEditMode(barcode: Barcode) {
        saveBarcodeEditState = UiState()
        editBarcodeNameQuery = barcode.itemName
        editBarcodeSelectedItem = Item(url = barcode.item, name = barcode.itemName, description = barcode.itemDescription, tags = emptyList())
        editBarcodeItemDescription = barcode.itemDescription
        editBarcodeDescription = barcode.description
        editBarcodeOwnerUrl = barcode.owner
        editBarcodeSelectedPerson = null
        editBarcodeOwnerQuery = ""
        editBarcodeLocationQuery = barcode.apiParentNames?.lastOrNull()?.code ?: ""
        editBarcodeRenameMode = false
        editBarcodeNewCode = barcode.code
        renameBarcodeState = UiState()
        editBarcodePendingImageBytes = null
        editBarcodeDeleteImage = false
        origEditNameQuery = barcode.itemName
        origEditItemDescription = barcode.itemDescription
        origEditDescription = barcode.description
        origEditOwnerUrl = barcode.owner
        origEditLocation = barcode.apiParentNames?.lastOrNull()?.code ?: ""
        if (barcode.owner != null) {
            viewModelScope.launch {
                editBarcodeOwnerQuery = resolveOwnerName(barcode.owner)
            }
        }
    }

    fun startBarcodeRename() {
        editBarcodeRenameMode = true
        editBarcodeNewCode = scannedBarcode.data?.code ?: ""
        renameBarcodeState = UiState()
    }

    fun cancelBarcodeRename() {
        editBarcodeRenameMode = false
        editBarcodeNewCode = scannedBarcode.data?.code ?: ""
        renameBarcodeState = UiState()
    }

    fun onEditBarcodeNewCodeScanned(code: String) {
        editBarcodeNewCode = code
    }

    // Change a barcode's code (the primary key) by recreating the entry under the new code
    // and re-pointing everything that referenced the old one, then deleting the original.
    // This is not atomic, so the original is only removed once the replacement is fully in place.
    fun renameBarcode() = viewModelScope.launch {
        val old = scannedBarcode.data ?: return@launch
        val newCode = editBarcodeNewCode.lowercase().trim()
        if (newCode.isBlank() || newCode == old.code) return@launch
        renameBarcodeState = UiState(isLoading = true)

        // The new code must be free.
        if (runCatching { repo.getBarcode(newCode) }.getOrNull() != null) {
            renameBarcodeState = UiState(error = "A barcode with code “$newCode” already exists.")
            return@launch
        }
        // Renaming an item that is currently on loan would silently drop it from the loan.
        if (old.apiLoanInfo?.loan == true) {
            renameBarcodeState = UiState(error = "This item is currently on loan. Return it before changing its code.")
            return@launch
        }

        // 1. Create the replacement, copying item, owner, parent and description.
        val created = runCatching {
            repo.createBarcode(
                CreateBarcodeRequest(
                    code = newCode,
                    item = old.item,
                    description = old.description,
                    owner = old.owner,
                    parent = old.parent
                )
            )
        }.getOrElse { renameBarcodeState = UiState(error = it.toUserMessage()); return@launch }

        // 2. Re-point children (their parent still points at the old code).
        val newUrl = ApiClient.getBarcodeUrl(newCode)
        val childRepointFailed = old.apiChildNames.orEmpty().any { child ->
            runCatching { repo.patchBarcodeParent(ApiClient.getBarcodeUrl(child.code), newUrl) }.isFailure
        }
        if (childRepointFailed) {
            runCatching { repo.deleteBarcode(newCode) } // roll back the replacement
            renameBarcodeState = UiState(error = "Could not move the contained barcodes. Nothing was changed.")
            return@launch
        }

        // 3. Delete the original.
        if (runCatching { repo.deleteBarcode(old.code) }.isFailure) {
            renameBarcodeState = UiState(
                error = "New barcode “$newCode” was created, but the old one (${old.code}) could not be removed. Please delete it manually."
            )
            return@launch
        }

        // 4. Settle on the renamed barcode.
        val refreshed = runCatching { repo.getBarcode(newCode) }.getOrNull() ?: created
        scannedBarcode = UiState(data = refreshed)
        barcodesNeedRefresh = true
        itemsNeedRefresh = true
        invalidateItemBarcodesCache(old.itemName)
        editBarcodeRenameMode = false
        renameBarcodeState = UiState(data = refreshed)
    }

    fun saveBarcodeEdit() = viewModelScope.launch {
        val barcode = scannedBarcode.data ?: return@launch
        saveBarcodeEditState = UiState(isLoading = true)
        val itemName = editBarcodeNameQuery.trim()
        val selectedItem = editBarcodeSelectedItem
        val itemDescription = editBarcodeItemDescription.trim()
        val description = editBarcodeDescription.trim()
        val ownerUrl = editBarcodeOwnerUrl
        val pendingImageBytes = editBarcodePendingImageBytes
        val itemUrl = if (selectedItem != null) {
            selectedItem.url
        } else {
            val existing = runCatching { repo.getItems(search = itemName, limit = 50) }
                .getOrNull()?.results?.find { it.name.equals(itemName, ignoreCase = true) }
            existing?.url ?: runCatching { repo.createItem(itemName, itemDescription) }
                .getOrElse { saveBarcodeEditState = UiState(error = it.toUserMessage()); return@launch }
                .url
        }
        runCatching {
            repo.updateBarcode(ApiClient.getBarcodeUrl(barcode.code), itemUrl, description, ownerUrl)
        }.onSuccess { updated ->
            val locationCode = editBarcodeLocationQuery.trim()
            val parentUrl = if (locationCode.isNotBlank()) ApiClient.getBarcodeUrl(locationCode) else null
            runCatching { repo.patchBarcodeParent(ApiClient.getBarcodeUrl(barcode.code), parentUrl) }
            if (pendingImageBytes != null && supportsImages) {
                runCatching { repo.uploadItemImage(itemUrl, pendingImageBytes) }
            } else if (editBarcodeDeleteImage && supportsImages) {
                runCatching { repo.clearItemImage(itemUrl) }
            }
            val refreshed = runCatching { repo.getBarcode(barcode.code) }.getOrNull() ?: updated
            scannedBarcode = UiState(data = refreshed)
            saveBarcodeEditState = UiState(data = refreshed)
            barcodesNeedRefresh = true
            itemsNeedRefresh = true
            // Item assignment may have moved from the old item to a new one.
            invalidateItemBarcodesCache(barcode.itemName, itemName)
            refreshItemDetail()
        }.onFailure {
            saveBarcodeEditState = UiState(error = it.toUserMessage())
        }
    }

    fun clearBarcodeEditState() {
        saveBarcodeEditState = UiState()
        editBarcodeNameQuery = ""
        editBarcodeSelectedItem = null
        editBarcodeItemDescription = ""
        editBarcodeDescription = ""
        editBarcodeOwnerQuery = ""
        editBarcodeOwnerUrl = null
        editBarcodeSelectedPerson = null
        editBarcodeLocationQuery = ""
        editBarcodePendingImageBytes = null
        editBarcodeDeleteImage = false
        editBarcodeRenameMode = false
        editBarcodeNewCode = ""
        renameBarcodeState = UiState()
    }

    fun fillOwnerWithCurrentUser() = viewModelScope.launch {
        val uname = username ?: return@launch
        val results = runCatching { repo.getPersons(search = uname, limit = 10) }
            .getOrNull()?.results ?: return@launch
        val person = results.find { it.nickname == uname } ?: results.firstOrNull() ?: return@launch
        val display = listOf(person.firstname, person.lastname)
            .filter { it.isNotBlank() }.joinToString(" ").ifBlank { person.nickname }
        newBarcodeOwnerQuery = display
        newBarcodeOwnerUrl = person.url
        newBarcodeSelectedPerson = person
    }

    suspend fun searchPersons(query: String): List<Person> {
        if (query.isBlank()) return emptyList()
        return runCatching { repo.getPersons(search = query, limit = 10) }
            .getOrNull()?.results ?: emptyList()
    }

    // Set the new-loan borrower to the logged-in user.
    fun fillLoanForWithCurrentUser() = viewModelScope.launch {
        val uname = username ?: return@launch
        val results = runCatching { repo.getPersons(search = uname, limit = 10) }
            .getOrNull()?.results ?: return@launch
        val person = results.find { it.nickname == uname } ?: results.firstOrNull() ?: return@launch
        loanForPersonQuery = listOf(person.firstname, person.lastname)
            .filter { it.isNotBlank() }.joinToString(" ").ifBlank { person.nickname }
        loanForSelectedPerson = person
    }

    fun resetLoanForPerson() { loanForPersonQuery = ""; loanForSelectedPerson = null }

    // The selected borrower's Person id (parsed from its URL), for the loan payload.
    private fun loanForPersonId(): Int? =
        loanForSelectedPerson?.url?.trimEnd('/')?.substringAfterLast('/')?.toIntOrNull()

    // A name was typed but no person picked: confirming would silently loan to the current user.
    val loanForPersonUnresolved: Boolean
        get() = isPrivileged && loanForPersonQuery.isNotBlank() && loanForPersonId() == null

    suspend fun searchBarcodes(query: String): List<Barcode> {
        if (query.isBlank()) return emptyList()
        val results = runCatching { repo.getBarcodes(search = query, limit = 20) }
            .getOrNull()?.results ?: return emptyList()
        val q = query.lowercase()
        return results.sortedWith(compareBy(
            { if (it.code.lowercase().startsWith(q)) 0 else if (it.code.lowercase().contains(q)) 1 else 2 },
            { it.itemName.lowercase() }
        ))
    }

    fun onNewBarcodeCodeScanned(code: String) {
        newBarcodeCode = code
    }

    fun onNewBarcodeParentScanned() {
        newBarcodeParentCode = pendingNewParent?.code ?: ""
        clearPendingNewParent()
    }

    fun onEditBarcodeParentScanned() {
        editBarcodeLocationQuery = pendingNewParent?.code ?: ""
        clearPendingNewParent()
    }

    suspend fun isBarcodeNew(code: String): Boolean {
        return try {
            repo.getBarcode(code)
            false
        } catch (e: retrofit2.HttpException) {
            e.code() == 404
        } catch (_: Exception) {
            false
        }
    }

    suspend fun searchItemsWithCounts(query: String): List<Pair<Item, Int>> {
        if (query.isBlank()) return emptyList()
        val items = runCatching { repo.getItems(search = query, limit = 10) }
            .getOrNull()?.results ?: return emptyList()
        return coroutineScope {
            items.map { item ->
                async { item to repo.getBarcodeCountForItem(item.name) }
            }.awaitAll()
        }
    }

    fun createNewBarcode() = viewModelScope.launch {
        newBarcodeState = UiState(isLoading = true)
        val code = newBarcodeCode.trim()
        val itemName = newBarcodeNameQuery.trim()
        val selectedItem = newBarcodeSelectedItem
        val itemDescription = newBarcodeItemDescription.trim()
        val description = newBarcodeDescription.trim()
        val parentCode = newBarcodeParentCode.trim()
        val ownerQuery = newBarcodeOwnerQuery
        val ownerUrl = newBarcodeOwnerUrl
        val pendingImageBytes = newBarcodePendingImageBytes

        val itemUrl = if (selectedItem != null) {
            selectedItem.url
        } else {
            val existing = runCatching { repo.getItems(search = itemName, limit = 50) }
                .getOrNull()?.results?.find { it.name.equals(itemName, ignoreCase = true) }
            existing?.url ?: runCatching { repo.createItem(itemName, itemDescription) }
                .getOrElse { newBarcodeState = UiState(error = it.localizedMessage); return@launch }
                .url
        }

        val parentUrl = if (parentCode.isNotBlank()) ApiClient.getBarcodeUrl(parentCode) else null

        runCatching {
            repo.createBarcode(CreateBarcodeRequest(code = code, item = itemUrl, description = description, owner = ownerUrl, parent = parentUrl))
        }.onSuccess { barcode ->
            prefs.edit().apply {
                putString("last_owner_display", ownerQuery)
                if (ownerUrl != null) putString("last_owner_url", ownerUrl) else remove("last_owner_url")
                apply()
            }
            val imageUploaded = pendingImageBytes != null && supportsImages &&
                runCatching { repo.uploadItemImage(itemUrl, pendingImageBytes) }.isSuccess
            val refreshed = if (imageUploaded) runCatching { repo.getBarcode(code) }.getOrNull() ?: barcode else barcode
            scannedBarcode = UiState(data = refreshed)
            barcodeJustCreated = true
            // When created from a barcode detail, treat it as an in-place link navigation from
            // that detail so back/delete reload it; otherwise start a fresh history.
            barcodeHistory = newBarcodeSourceDetail?.let { (barcodeHistory + it).takeLast(20) } ?: emptyList()
            barcodeForwardHistory = emptyList()
            barcodeListContext = null
            childLoanInfos = emptyMap()
            contentScanActive = false
            addContentScanActive = false
            contentFateOverrides = emptySet()
            saveContentState = UiState()
            pendingNewParent = null
            saveParentState = UiState()
            barcodesNeedRefresh = true
            itemsNeedRefresh = true
            // A new barcode now belongs to this item.
            invalidateItemBarcodesCache(itemName)
            newBarcodeState = UiState(data = barcode)
        }.onFailure {
            newBarcodeState = UiState(error = it.toUserMessage())
        }
    }

    fun generateNextAvailableBarcode() = viewModelScope.launch {
        if (newBarcodeGenerating) return@launch
        newBarcodeState = UiState()
        newBarcodeGenerating = true
        var code = newBarcodeCode
        for (i in 0 until 100) {
            val exists = runCatching { repo.getBarcode(code) }.getOrNull() != null
            if (!exists) {
                newBarcodeCode = code
                newBarcodeGenerating = false
                return@launch
            }
            code = incrementBarcodeCode(code)
        }
        newBarcodeCode = code
        newBarcodeGenerating = false
    }

    private fun incrementBarcodeCode(code: String): String {
        val match = Regex("(\\d+)$").find(code)
        return if (match != null) {
            val digits = match.value
            val number = digits.toLong() + 1
            code.dropLast(digits.length) + number.toString()
        } else {
            code + "0"
        }
    }

    fun enterReadonlyMode(url: String) {
        if (url.isNotBlank()) {
            serverUrl = url
            prefs.edit().putString("server_url", url).apply()
            ApiClient.reset()
            ApiClient.configure(url)
        }
        readonlyMode = true
    }

    fun exitReadonlyMode() {
        readonlyMode = false
    }

    // Reset the Home → Verify camera back to its initial "scan a location" phase.
    fun clearVerifyState() {
        verifyPhase = VerifyPhase.LOCATION
    }

    // Home → Verify camera. The first scan picks the location: it is loaded as the detail barcode
    // and content-verify mode is turned on, so subsequent scans (and the Barcode Detail page we
    // land on) reuse the normal content-scan pipeline. Later scans add the location's contents.
    suspend fun onVerifyBarcodeScanned(code: String): ScanResult {
        return when (verifyPhase) {
            VerifyPhase.LOCATION -> {
                val ok = tryLoadBarcode(code)
                if (!ok) return ScanResult.NOT_FOUND
                contentScanActive = true
                contentScanAdditive = false
                verifyPhase = VerifyPhase.CONTENT
                ScanResult.FOUND_NEW
            }
            VerifyPhase.CONTENT -> onContentBarcodeScanned(code)
        }
    }

    // Shared keep/drop/add rule for the content-verify save. Default fate by column —
    // matched (in DB + scanned) kept, missing (in DB, not scanned) dropped, new (scanned, not in
    // DB) added — flipped when the user overrode it in adjust mode. On-loan children stay attached.
    private fun resolveKept(locked: Boolean, inDb: Boolean, scanned: Boolean, overridden: Boolean): Boolean {
        if (locked) return true
        val defaultIn = if (inDb) scanned else true
        return defaultIn != overridden
    }

    fun resetLoanState() { loanState = UiState(); loanConflictMessage = null }

    fun checkAuth() = viewModelScope.launch {
        auth = UiState(isLoading = true)
        runCatching { repo.getAuthStatus() }
            .onSuccess { auth = UiState(data = it) }
            .onFailure { auth = UiState(error = it.message) }
        initialAuthInProgress = false
    }

    fun login(username: String, password: String) = viewModelScope.launch {
        auth = UiState(isLoading = true)
        runCatching { repo.login(username, password) }
            .onSuccess { auth = UiState(data = it) }
            .onFailure { e ->
                val msg = if (e is retrofit2.HttpException && e.code() == 400)
                    "Invalid username or password."
                else
                    e.localizedMessage
                auth = UiState(error = msg)
            }
    }

    fun logout() = viewModelScope.launch {
        runCatching { repo.logout() }
            .onSuccess {
                ApiClient.reset()
                ApiClient.configure(serverUrl)
                auth = UiState(data = it)
                selectedBarcodes = emptySet()
                resetLoanForPerson()
            }
            .onFailure { auth = UiState(error = it.localizedMessage) }
    }

    fun loadItems(search: String? = null, noBarcodes: Boolean = itemsNoBarcodeFilter) {
        if (search != null) itemsSearch = search
        if (search == null && !itemsNeedRefresh && items.data != null) return
        itemsNeedRefresh = false
        itemsGeneration++

        val effectiveSearch = search ?: itemsSearch.takeIf { it.isNotBlank() }

        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            if (!search.isNullOrBlank()) delay(300)
            items = UiState(isLoading = true)
            runCatching { repo.getItems(effectiveSearch, noBarcodes = noBarcodes) }
                .onSuccess { items = UiState(data = it.results); itemsNextPage = it.next; itemsCount = it.count }
                .onFailure { if (it is CancellationException) throw it; items = UiState(error = it.localizedMessage) }
        }
    }

    fun toggleItemsNoBarcodeFilter() {
        itemsNoBarcodeFilter = !itemsNoBarcodeFilter
        itemsNeedRefresh = true
        loadItems()
    }

    fun loadMoreItems() {
        val next = itemsNextPage ?: return
        viewModelScope.launch {
            runCatching { repo.getItemsPage(next) }
                .onSuccess { items = UiState(data = (items.data ?: emptyList()) + it.results); itemsNextPage = it.next }
        }
    }

    fun loadBarcodes(search: String? = null, noParent: Boolean = barcodesNoParentFilter) {
        val returning = barcodesReturnFromDetail
        barcodesReturnFromDetail = false
        if (returning && barcodes.data != null && !barcodesNeedRefresh) return
        if (search == null && !barcodesNeedRefresh && barcodes.data != null) return
        barcodesNeedRefresh = false
        barcodesGeneration++

        val textSearch = (search ?: barcodesSearch).takeIf { it.isNotBlank() }
        // filterset_fields uses ModelChoiceFilter which expects the numeric PK, not the full URL
        val ownerIds = selectedOwners.map { it.url.trimEnd('/').substringAfterLast('/') }

        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            if (!search.isNullOrBlank()) delay(300)
            barcodes = UiState(isLoading = true)
            if (ownerIds.size <= 1) {
                runCatching { repo.getBarcodes(textSearch, noParent = noParent, owner = ownerIds.firstOrNull()) }
                    .onSuccess { barcodes = UiState(data = it.results); barcodesNextPage = it.next; barcodesCount = it.count }
                    .onFailure { if (it is CancellationException) throw it; barcodes = UiState(error = it.localizedMessage) }
            } else {
                try {
                    coroutineScope {
                        val jobs = ownerIds.map { ownerId ->
                            async { repo.getBarcodes(textSearch, limit = 200, noParent = noParent, owner = ownerId) }
                        }
                        val results = jobs.awaitAll()
                        val merged = results.flatMap { it.results }.distinctBy { it.code }.sortedBy { it.code }
                        barcodes = UiState(data = merged)
                        barcodesNextPage = null
                        barcodesCount = results.sumOf { it.count }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    barcodes = UiState(error = e.localizedMessage)
                }
            }
        }
    }

    fun loadMoreBarcodes() {
        val next = barcodesNextPage ?: return
        viewModelScope.launch {
            runCatching { repo.getBarcodesPage(next) }
                .onSuccess { barcodes = UiState(data = (barcodes.data ?: emptyList()) + it.results); barcodesNextPage = it.next }
        }
    }

    fun loadPersons(search: String? = null) {
        if (search != null) personsSearch = search
        if (search == null && !personsNeedRefresh && persons.data != null) return
        personsNeedRefresh = false
        personsGeneration++

        val effectiveSearch = search ?: personsSearch.takeIf { it.isNotBlank() }

        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            if (!search.isNullOrBlank()) delay(300)
            persons = UiState(isLoading = true)
            runCatching { repo.getPersons(effectiveSearch) }
                .onSuccess { persons = UiState(data = it.results); personsNextPage = it.next; personsCount = it.count }
                .onFailure { if (it is CancellationException) throw it; persons = UiState(error = it.localizedMessage) }
        }
    }

    fun loadMorePersons() {
        val next = personsNextPage ?: return
        viewModelScope.launch {
            runCatching { repo.getPersonsPage(next) }
                .onSuccess { persons = UiState(data = (persons.data ?: emptyList()) + it.results); personsNextPage = it.next }
        }
    }

    fun refreshPersons() {
        personsNeedRefresh = true
        loadPersons()
    }

    fun loadLoans(status: String? = null) = viewModelScope.launch {
        if (status != null && status != loansStatusFilter) {
            loansStatusFilter = status
            loansNeedRefresh = true
            loansGeneration++
        }
        if (!loansNeedRefresh && loans.data != null) return@launch
        loansNeedRefresh = false
        loans = UiState(isLoading = true)
        runCatching { repo.getLoans(loansStatusFilter.takeIf { it.isNotBlank() }) }
            .onSuccess { loans = UiState(data = it.results); loansNextPage = it.next; loansCount = it.count }
            .onFailure { loans = UiState(error = it.localizedMessage) }
    }

    fun refreshLoans() {
        loansNeedRefresh = true
        loadLoans()
    }

    fun loadMoreLoans() {
        val next = loansNextPage ?: return
        viewModelScope.launch {
            runCatching { repo.getLoansPage(next) }
                .onSuccess { loans = UiState(data = (loans.data ?: emptyList()) + it.results); loansNextPage = it.next }
        }
    }

    fun loadMyLoans(status: String? = null) = viewModelScope.launch {
        if (status != null && status != myLoansStatusFilter) {
            myLoansStatusFilter = status
            myLoansNeedRefresh = true
            myLoansGeneration++
        }
        if (!myLoansNeedRefresh && myLoans.data != null) return@launch
        myLoansNeedRefresh = false
        myLoans = UiState(isLoading = true)
        runCatching { repo.getMyLoans(myLoansStatusFilter.takeIf { it.isNotBlank() }) }
            .onSuccess { myLoans = UiState(data = it.results); myLoansNextPage = it.next; myLoansCount = it.count }
            .onFailure { myLoans = UiState(error = it.localizedMessage) }
    }

    fun refreshMyLoans() {
        myLoansNeedRefresh = true
        loadMyLoans()
    }

    fun loadMoreMyLoans() {
        val next = myLoansNextPage ?: return
        viewModelScope.launch {
            runCatching { repo.getMyLoansPage(next) }
                .onSuccess { myLoans = UiState(data = (myLoans.data ?: emptyList()) + it.results); myLoansNextPage = it.next }
        }
    }

    fun deleteBarcode(code: String) = viewModelScope.launch {
        deleteBarcodeState = UiState(isLoading = true)
        val deletedItemName = scannedBarcode.data?.takeIf { it.code == code }?.itemName
        runCatching { repo.deleteBarcode(code) }
            .onSuccess {
                deleteBarcodeState = UiState(data = Unit)
                barcodesReturnFromDetail = false
                barcodesNeedRefresh = true
                // The deleted barcode no longer belongs to its item.
                invalidateItemBarcodesCache(deletedItemName)
                refreshItemDetail()
            }
            .onFailure { deleteBarcodeState = UiState(error = it.toUserMessage()) }
    }

    fun resetDeleteBarcodeState() { deleteBarcodeState = UiState() }

    // Drop cached barcode lists for the given item names (the barcode set of those items
    // has changed), so a later visit re-fetches. Blank/null names are ignored.
    private fun invalidateItemBarcodesCache(vararg itemNames: String?) {
        itemNames.forEach { name -> name?.takeIf { it.isNotBlank() }?.let { itemBarcodesCache.remove(it) } }
    }

    private fun loadItemBarcodes(item: Item, forceRefresh: Boolean = false) {
        val cached = itemBarcodesCache[item.name]
        if (cached != null && !forceRefresh) {
            itemBarcodes = UiState(data = cached)
            return
        }
        itemBarcodes = UiState(isLoading = true)
        viewModelScope.launch {
            runCatching { repo.getBarcodesByItem(item.name) }
                .onSuccess { itemBarcodesCache[item.name] = it; itemBarcodes = UiState(data = it) }
                .onFailure { itemBarcodes = UiState(error = it.localizedMessage) }
        }
    }

    fun openItemDetail(item: Item) {
        currentItem = item
        deleteItemState = UiState()
        itemListContext = null
        loadItemBarcodes(item)
    }

    fun openItemFromList(list: List<Item>, index: Int) {
        openItemDetail(list[index])
        itemListContext = list
        itemListIndex = index
    }

    fun navigateToItemInList(index: Int) {
        val list = itemListContext ?: return
        if (index !in list.indices) return
        val item = list[index]
        currentItem = item
        deleteItemState = UiState()
        itemListIndex = index
        loadItemBarcodes(item)
    }

    fun deleteItem() = viewModelScope.launch {
        val item = currentItem ?: return@launch
        deleteItemState = UiState(isLoading = true)
        runCatching { repo.deleteItem(item.url) }
            .onSuccess { deleteItemState = UiState(data = Unit); itemsNeedRefresh = true }
            .onFailure { deleteItemState = UiState(error = it.toUserMessage()) }
    }

    fun resetDeleteItemState() { deleteItemState = UiState() }

    fun enterItemEditMode(item: Item) {
        saveItemEditState = UiState()
        editItemNameQuery = item.name
        editItemDescription = item.description
    }

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    fun saveItemEdit() = viewModelScope.launch {
        val item = currentItem ?: return@launch
        val pendingImageBytes = editItemPendingImageBytes
        saveItemEditState = UiState(isLoading = true)
        runCatching {
            repo.updateItem(item.url, editItemNameQuery.trim(), editItemDescription.trim())
        }.onSuccess { updated ->
            val finalItem = if (pendingImageBytes != null && supportsImages) {
                runCatching { repo.uploadItemImage(updated.url, pendingImageBytes) }.getOrNull() ?: updated
            } else if (editItemDeleteImage && supportsImages) {
                val oldImageUrl = updated.image
                val cleared = runCatching { repo.clearItemImage(updated.url) }.getOrNull() ?: updated
                if (oldImageUrl != null) {
                    imageLoader.memoryCache?.remove(MemoryCache.Key(oldImageUrl))
                    imageLoader.diskCache?.remove(oldImageUrl)
                }
                cleared
            } else {
                updated
            }
            currentItem = finalItem
            saveItemEditState = UiState(data = finalItem)
            itemsNeedRefresh = true
            barcodesNeedRefresh = true
            val barcodeCode = scannedBarcode.data?.let { if (it.item == item.url) it.code else null }
            if (barcodeCode != null) {
                val refreshed = runCatching { repo.getBarcode(barcodeCode) }.getOrNull()
                if (refreshed != null) scannedBarcode = UiState(data = refreshed)
            }
        }.onFailure {
            saveItemEditState = UiState(error = it.toUserMessage())
        }
    }

    fun clearItemEditState() {
        saveItemEditState = UiState()
        editItemNameQuery = ""
        editItemDescription = ""
        editItemPendingImageBytes = null
        editItemDeleteImage = false
    }

    fun openPersonDetail(person: Person) {
        currentPerson = person
        deletePersonState = UiState()
        personListContext = null
    }

    fun openPersonFromList(list: List<Person>, index: Int) {
        openPersonDetail(list[index])
        personListContext = list
        personListIndex = index
    }

    fun navigateToPersonInList(index: Int) {
        val list = personListContext ?: return
        if (index !in list.indices) return
        currentPerson = list[index]
        deletePersonState = UiState()
        personListIndex = index
    }

    private fun replacePersonInList(person: Person) {
        personListContext?.let { list ->
            val idx = list.indexOfFirst { it.url == person.url }
            if (idx >= 0) personListContext = list.toMutableList().also { it[idx] = person }
        }
    }

    fun refreshPersonDetail() = viewModelScope.launch {
        val person = currentPerson ?: return@launch
        val refreshed = runCatching { repo.getPersonByUrl(person.url) }.getOrNull() ?: return@launch
        currentPerson = refreshed
        replacePersonInList(refreshed)
    }

    fun deletePerson() = viewModelScope.launch {
        val person = currentPerson ?: return@launch
        deletePersonState = UiState(isLoading = true)
        runCatching { repo.deletePerson(person.url) }
            .onSuccess { deletePersonState = UiState(data = Unit); personsNeedRefresh = true }
            .onFailure { deletePersonState = UiState(error = it.toUserMessage()) }
    }

    fun resetDeletePersonState() { deletePersonState = UiState() }

    fun enterPersonEditMode(person: Person) {
        savePersonEditState = UiState()
        editPersonNickname = person.nickname
        editPersonFirstname = person.firstname
        editPersonLastname = person.lastname
        editPersonEmail = person.email
    }

    fun savePersonEdit() = viewModelScope.launch {
        val person = currentPerson ?: return@launch
        savePersonEditState = UiState(isLoading = true)
        runCatching {
            repo.updatePerson(
                person.url,
                editPersonNickname.trim(),
                editPersonFirstname.trim(),
                editPersonLastname.trim(),
                editPersonEmail.trim()
            )
        }.onSuccess { updated ->
            currentPerson = updated
            savePersonEditState = UiState(data = updated)
            personsNeedRefresh = true
            replacePersonInList(updated)
        }.onFailure {
            savePersonEditState = UiState(error = it.toUserMessage())
        }
    }

    fun clearPersonEditState() {
        savePersonEditState = UiState()
        editPersonNickname = ""
        editPersonFirstname = ""
        editPersonLastname = ""
        editPersonEmail = ""
    }

    fun prepareNewPerson() {
        newPersonState = UiState()
        newPersonNickname = ""
        newPersonFirstname = ""
        newPersonLastname = ""
        newPersonEmail = ""
    }

    fun createNewPerson() = viewModelScope.launch {
        newPersonState = UiState(isLoading = true)
        runCatching {
            repo.createPerson(
                newPersonNickname.trim(),
                newPersonFirstname.trim(),
                newPersonLastname.trim(),
                newPersonEmail.trim()
            )
        }.onSuccess { person ->
            currentPerson = person
            personListContext = null
            newPersonState = UiState(data = person)
            personsNeedRefresh = true
        }.onFailure {
            newPersonState = UiState(error = it.toUserMessage())
        }
    }

    fun clearNewPersonState() {
        newPersonState = UiState()
        newPersonNickname = ""
        newPersonFirstname = ""
        newPersonLastname = ""
        newPersonEmail = ""
    }

    fun loadBarcode(code: String, restoreContentSession: Boolean = false) = viewModelScope.launch {
        barcodeJustCreated = false
        pendingNewParent = null
        saveParentState = UiState()
        childLoanJob?.cancel()
        childLoanInfos = emptyMap()
        scannedBarcode = UiState(isLoading = true)
        scannedChildCodes = emptySet()
        newScannedBarcodes = emptyList()
        contentScanActive = false
        addContentScanActive = false
        contentScanAdditive = false
        contentFateOverrides = emptySet()
        saveContentState = UiState()
        if (restoreContentSession) contentSessions[code]?.let { s ->
            scannedChildCodes = s.scannedChildCodes
            newScannedBarcodes = s.newScannedBarcodes
            contentScanActive = s.contentActive
            addContentScanActive = s.addActive
            contentScanAdditive = s.additive
        }
        runCatching { repo.getBarcode(code) }
            .onSuccess { barcode ->
                scannedBarcode = UiState(data = barcode)
                loadChildLoanInfos(barcode.apiChildNames ?: emptyList())
            }
            .onFailure { scannedBarcode = UiState(error = it.localizedMessage) }
    }

    private fun loadChildLoanInfos(children: List<ChildInfo>) {
        if (children.isEmpty()) return
        childLoanJob = viewModelScope.launch {
            val pairs = children.map { child ->
                async { child.code to runCatching { repo.getBarcode(child.code) }.getOrNull()?.apiLoanInfo }
            }.awaitAll()
            childLoanInfos = pairs.mapNotNull { (code, info) -> info?.let { code to it } }.toMap()
        }
    }

    fun clearScannedBarcode() {
        scannedBarcode = UiState()
        barcodeHistory = emptyList()
        barcodeForwardHistory = emptyList()
        contentSessions.clear()
        pendingNewParent = null
        saveParentState = UiState()
        addContentScanActive = false
    }

    // --- Barcode link navigation with back/forward history ---

    // Remember (or forget) the current barcode's in-progress content/verify scan so it can be
    // restored when the user navigates back/forward to it through the barcode-link history.
    private fun snapshotContentSession(code: String) {
        if (contentScanActive || addContentScanActive ||
            scannedChildCodes.isNotEmpty() || newScannedBarcodes.isNotEmpty()) {
            contentSessions[code] = ContentSession(
                contentActive = contentScanActive,
                addActive = addContentScanActive,
                additive = contentScanAdditive,
                scannedChildCodes = scannedChildCodes,
                newScannedBarcodes = newScannedBarcodes
            )
        } else {
            contentSessions.remove(code)
        }
    }

    fun navigateToBarcode(code: String) {
        val currentCode = scannedBarcode.data?.code ?: return
        snapshotContentSession(currentCode)
        barcodeHistory = (barcodeHistory + currentCode).takeLast(20)
        barcodeForwardHistory = emptyList()
        barcodeListContext = null
        // Following a link loads the target fresh; the back/forward steps restore sessions.
        loadBarcode(code)
    }

    fun popBarcodeHistory(): String? {
        if (barcodeHistory.isEmpty()) return null
        val currentCode = scannedBarcode.data?.code
        if (currentCode != null) snapshotContentSession(currentCode)
        val prev = barcodeHistory.last()
        barcodeHistory = barcodeHistory.dropLast(1)
        if (currentCode != null) barcodeForwardHistory = (barcodeForwardHistory + currentCode).takeLast(20)
        return prev
    }

    fun navigateForward() {
        if (barcodeForwardHistory.isEmpty()) return
        val currentCode = scannedBarcode.data?.code
        if (currentCode != null) snapshotContentSession(currentCode)
        val next = barcodeForwardHistory.last()
        barcodeForwardHistory = barcodeForwardHistory.dropLast(1)
        if (currentCode != null) barcodeHistory = (barcodeHistory + currentCode).takeLast(20)
        loadBarcode(next, restoreContentSession = true)
    }

    // --- New parent scanning ---

    suspend fun setPendingNewParent(code: String): Boolean =
        runCatching { repo.getBarcode(code) }
            .onSuccess { pendingNewParent = it }
            .isSuccess

    fun clearPendingNewParent() {
        pendingNewParent = null
        saveParentState = UiState()
    }

    fun saveNewParent(barcode: Barcode) = viewModelScope.launch {
        val parent = pendingNewParent ?: return@launch
        saveParentState = UiState(isLoading = true)
        val parentUrl = ApiClient.getBarcodeUrl(parent.code)
        runCatching { repo.patchBarcodeParent(ApiClient.getBarcodeUrl(barcode.code), parentUrl) }
            .onSuccess {
                val newParentNames = (parent.apiParentNames ?: emptyList()) + listOf(
                    ChildInfo(name = "${parent.itemName} (${parent.code})", code = parent.code)
                )
                scannedBarcode = UiState(data = barcode.copy(apiParentNames = newParentNames))
                pendingNewParent = null
                saveParentState = UiState(data = Unit)
            }
            .onFailure { saveParentState = UiState(error = it.localizedMessage) }
    }

    // --- Content scanning ---

    fun startContentScan() {
        contentScanAdditive = scannedChildCodes.isNotEmpty() || newScannedBarcodes.isNotEmpty()
        if (contentScanActive || addContentScanActive) {
            contentScanActive = true
            addContentScanActive = false
            return
        }
        saveContentState = UiState()
        contentScanActive = true
        addContentScanActive = false
    }

    fun startAddContentScan() {
        if (!contentScanActive && !addContentScanActive) {
            newScannedBarcodes = emptyList()
            saveContentState = UiState()
        }
        addContentScanActive = true
        contentScanActive = false
    }

    private fun List<Barcode>.sortedByNameThenCode() =
        sortedWith(compareBy({ it.itemName.lowercase() }, { it.code }))

    fun addBarcodeToContent(barcode: Barcode) {
        val currentBarcode = scannedBarcode.data ?: return
        if (newScannedBarcodes.any { it.code == barcode.code }) return
        if (currentBarcode.apiChildNames?.any { it.code == barcode.code } == true) return
        // Never let an ancestor (location / breadcrumb chain) be added as content; that would make a
        // barcode a child of its own descendant (a parent/child cycle).
        if (barcode.code == currentBarcode.code) return
        if (currentBarcode.apiParentNames?.any { it.code == barcode.code } == true) return
        if (!contentScanActive && !addContentScanActive) {
            newScannedBarcodes = emptyList()
            saveContentState = UiState()
        }
        addContentScanActive = true
        newScannedBarcodes = (newScannedBarcodes + barcode).sortedByNameThenCode()
    }

    fun onContentScanDone() { contentScanDoneTrigger++ }

    fun cancelContentScan() {
        scannedChildCodes = emptySet()
        newScannedBarcodes = emptyList()
        contentScanActive = false
        addContentScanActive = false
        contentFateOverrides = emptySet()
        saveContentState = UiState()
    }

    suspend fun onContentBarcodeScanned(code: String): ScanResult {
        val currentBarcode = scannedBarcode.data ?: return ScanResult.NOT_FOUND
        if (code in scannedChildCodes || newScannedBarcodes.any { it.code == code }) return ScanResult.DUPLICATE
        val isExistingChild = currentBarcode.apiChildNames?.any { it.code == code } == true
        return if (isExistingChild) {
            scannedChildCodes = scannedChildCodes + code
            ScanResult.FOUND_EXISTING
        } else {
            val b = runCatching { repo.getBarcode(code) }.getOrNull() ?: return ScanResult.NOT_FOUND
            newScannedBarcodes = (newScannedBarcodes + b).sortedByNameThenCode()
            ScanResult.FOUND_NEW
        }
    }

    suspend fun onAddContentBarcodeScanned(code: String): ScanResult {
        val currentBarcode = scannedBarcode.data ?: return ScanResult.NOT_FOUND
        if (newScannedBarcodes.any { it.code == code }) return ScanResult.DUPLICATE
        if (currentBarcode.apiChildNames?.any { it.code == code } == true) return ScanResult.FOUND_EXISTING
        val b = runCatching { repo.getBarcode(code) }.getOrNull() ?: return ScanResult.NOT_FOUND
        newScannedBarcodes = (newScannedBarcodes + b).sortedByNameThenCode()
        return ScanResult.FOUND_NEW
    }

    suspend fun tryLoadBarcode(code: String): Boolean {
        barcodeHistory = emptyList()
        barcodeForwardHistory = emptyList()
        pendingNewParent = null
        saveParentState = UiState()
        childLoanJob?.cancel()
        childLoanInfos = emptyMap()
        scannedBarcode = UiState(isLoading = true)
        scannedChildCodes = emptySet()
        newScannedBarcodes = emptyList()
        contentScanActive = false
        addContentScanActive = false
        contentFateOverrides = emptySet()
        saveContentState = UiState()
        return runCatching { repo.getBarcode(code) }
            .onSuccess { barcode ->
                scannedBarcode = UiState(data = barcode)
                loadChildLoanInfos(barcode.apiChildNames ?: emptyList())
            }
            .onFailure { scannedBarcode = UiState() }
            .isSuccess
    }

    // On-loan children are physically out, so the content verify keeps them attached and locked.
    fun isContentChildLocked(code: String): Boolean = childLoanInfos[code]?.loan == true

    // Whether a Barcode Detail content row will be inside the parent after save. See resolveKept().
    fun isContentChildKept(code: String): Boolean {
        val parent = scannedBarcode.data ?: return true
        return resolveKept(
            locked = isContentChildLocked(code),
            inDb = (parent.apiChildNames ?: emptyList()).any { it.code == code },
            scanned = code in scannedChildCodes,
            overridden = code in contentFateOverrides
        )
    }

    fun toggleContentFate(code: String) {
        if (isContentChildLocked(code)) return
        contentFateOverrides =
            if (code in contentFateOverrides) contentFateOverrides - code else contentFateOverrides + code
    }

    fun saveContentChanges(parentBarcode: Barcode) = viewModelScope.launch {
        saveContentState = UiState(isLoading = true)
        val children = parentBarcode.apiChildNames ?: emptyList()
        val parentUrl = ApiClient.getBarcodeUrl(parentBarcode.code)
        val errors = mutableListOf<String>()

        val toAttach = newScannedBarcodes.filter { isContentChildKept(it.code) }
        val toDetach = children.filter { !isContentChildKept(it.code) }

        for (b in toAttach) {
            runCatching { repo.patchBarcodeParent(ApiClient.getBarcodeUrl(b.code), parentUrl) }
                .onFailure { errors.add(it.localizedMessage ?: b.code) }
        }
        for (child in toDetach) {
            runCatching { repo.patchBarcodeParent(ApiClient.getBarcodeUrl(child.code), null) }
                .onFailure { errors.add(it.localizedMessage ?: child.code) }
        }

        if (errors.isEmpty()) {
            scannedChildCodes = emptySet()
            newScannedBarcodes = emptyList()
            contentScanActive = false
            contentFateOverrides = emptySet()
            saveContentState = UiState(data = Unit)
            val refreshed = runCatching { repo.getBarcode(parentBarcode.code) }.getOrNull() ?: parentBarcode
            scannedBarcode = UiState(data = refreshed)
            loadChildLoanInfos(refreshed.apiChildNames ?: emptyList())
        } else {
            saveContentState = UiState(error = errors.joinToString("\n"))
        }
    }

    fun saveAddedContent(parentBarcode: Barcode) = viewModelScope.launch {
        saveContentState = UiState(isLoading = true)
        val parentUrl = ApiClient.getBarcodeUrl(parentBarcode.code)
        val errors = mutableListOf<String>()

        for (b in newScannedBarcodes) {
            runCatching { repo.patchBarcodeParent(ApiClient.getBarcodeUrl(b.code), parentUrl) }
                .onFailure { errors.add(it.localizedMessage ?: b.code) }
        }

        if (errors.isEmpty()) {
            newScannedBarcodes = emptyList()
            addContentScanActive = false
            saveContentState = UiState(data = Unit)
            val refreshed = runCatching { repo.getBarcode(parentBarcode.code) }.getOrNull() ?: parentBarcode
            scannedBarcode = UiState(data = refreshed)
            loadChildLoanInfos(refreshed.apiChildNames ?: emptyList())
        } else {
            saveContentState = UiState(error = errors.joinToString("\n"))
        }
    }

    fun refreshBarcodes() {
        barcodesNeedRefresh = true
        barcodesReturnFromDetail = false
        loadBarcodes()
    }

    fun refreshItems() {
        itemsNeedRefresh = true
        loadItems()
    }

    fun updateBarcodesSearch(query: String) {
        barcodesSearch = query
        loadBarcodes(query)
    }

    fun toggleBarcodesNoParentFilter() {
        barcodesNoParentFilter = !barcodesNoParentFilter
        loadBarcodes(barcodesSearch)
    }

    fun updateOwnerSearchQuery(query: String) {
        ownerSearchQuery = query
        ownerSearchJob?.cancel()
        if (query.length < 2) {
            ownerSuggestions = emptyList()
            return
        }
        ownerSearchJob = viewModelScope.launch {
            delay(300)
            val results = runCatching { repo.getPersons(search = query, limit = 10) }
                .getOrNull()?.results ?: emptyList()
            ownerSuggestions = results.sortedBy { it.nickname.lowercase() }
        }
    }

    fun selectOnlyOwnerPerson(person: Person) {
        selectedOwners = listOf(person)
        ownerSearchQuery = ""
        ownerSuggestions = emptyList()
        loadBarcodes(barcodesSearch)
    }

    fun toggleOwnerPersonSelection(person: Person) {
        selectedOwners = if (selectedOwners.any { it.url == person.url })
            selectedOwners.filter { it.url != person.url }
        else
            selectedOwners + person
        loadBarcodes(barcodesSearch)
    }

    fun removeOwnerPerson(person: Person) {
        selectedOwners = selectedOwners.filter { it.url != person.url }
        loadBarcodes(barcodesSearch)
    }

    fun clearOwnerFilter() {
        selectedOwners = emptyList()
        ownerSearchQuery = ""
        ownerSuggestions = emptyList()
        loadBarcodes(barcodesSearch)
    }

    // Drop every barcode filter (no-location + owners) in a single reload.
    fun clearBarcodeFilters() {
        barcodesNoParentFilter = false
        selectedOwners = emptyList()
        ownerSearchQuery = ""
        ownerSuggestions = emptyList()
        loadBarcodes(barcodesSearch)
    }

    fun updateFiltersExpanded(expanded: Boolean) {
        filtersExpanded = expanded
        viewModelScope.launch {
            getApplication<Application>().appDataStore.edit { prefs ->
                prefs[FILTERS_EXPANDED_KEY] = expanded
            }
        }
    }

    fun refreshBarcodeDetail() {
        val code = scannedBarcode.data?.code ?: return
        loadBarcode(code)
    }

    fun refreshItemDetail() {
        val item = currentItem ?: return
        loadItemBarcodes(item, forceRefresh = true)
    }

    fun openBarcodeFromList(list: List<Barcode>, index: Int) {
        barcodesReturnFromDetail = true
        barcodeHistory = emptyList()
        barcodeForwardHistory = emptyList()
        contentSessions.clear()
        barcodeListContext = list
        barcodeListIndex = index
        loadBarcode(list[index].code)
    }

    fun navigateToBarcodeInList(index: Int) {
        val list = barcodeListContext ?: return
        if (index !in list.indices) return
        barcodeHistory = emptyList()
        barcodeForwardHistory = emptyList()
        contentSessions.clear()
        barcodeListIndex = index
        loadBarcode(list[index].code)
    }

    fun clearBarcodeListContext() { barcodeListContext = null }

    fun toggleBarcodeSelection(code: String, knownBarcode: Barcode? = null) {
        if (code in selectedBarcodes) {
            selectedBarcodes = selectedBarcodes - code
            selectedBarcodeDetails = selectedBarcodeDetails - code
        } else {
            selectedBarcodes = selectedBarcodes + code
            val detail = knownBarcode ?: scannedBarcode.data?.takeIf { it.code == code }
            detail?.let { selectedBarcodeDetails = selectedBarcodeDetails + (code to it) }
        }
        loanState = UiState()
    }

    fun clearBarcodeSelection() {
        selectedBarcodes = emptySet()
        selectedBarcodeDetails = emptyMap()
        loanState = UiState()
        loanConflictMessage = null
    }

    fun expressLoan(barcode: Barcode) {
        selectedBarcodes = setOf(barcode.code)
        selectedBarcodeDetails = mapOf(barcode.code to barcode)
        loanState = UiState()
        loanConflictMessage = null
    }

    fun openLoanFromList(list: List<Loan>, index: Int, fromMyLoans: Boolean) {
        loanListContext = list
        loanListIndex = index
        loanListFromMyLoans = fromMyLoans
        openLoan(list[index], fromMyLoans)
        saveCurrentLoanToTab()
    }

    fun navigateToLoanInList(index: Int) {
        val list = loanListContext ?: return
        if (index !in list.indices) return
        loanListIndex = index
        openLoan(list[index], loanListFromMyLoans)
        saveCurrentLoanToTab()
    }

    private fun saveCurrentLoanToTab() {
        if (loanListFromMyLoans) {
            myLoansTabLoan = currentLoan
            myLoansTabContext = loanListContext
            myLoansTabIndex = loanListIndex
        } else {
            loansTabLoan = currentLoan
            loansTabContext = loanListContext
            loansTabIndex = loanListIndex
        }
    }

    // Restore the loan detail the given tab was last showing. Returns false if that tab
    // has no open loan detail (the caller should then show the list instead).
    fun restoreLoanTab(fromMyLoans: Boolean): Boolean {
        val loan = (if (fromMyLoans) myLoansTabLoan else loansTabLoan) ?: return false
        loanListContext = if (fromMyLoans) myLoansTabContext else loansTabContext
        loanListIndex = if (fromMyLoans) myLoansTabIndex else loansTabIndex
        loanListFromMyLoans = fromMyLoans
        openLoan(loan, fromMyLoans)
        return true
    }

    fun clearLoanListContext() { loanListContext = null }

    // Leaving a loan detail (back): forget that tab's open loan.
    fun closeLoanDetail() {
        if (currentLoanOriginMyLoans) {
            myLoansTabLoan = null; myLoansTabContext = null; myLoansTabIndex = 0
        } else {
            loansTabLoan = null; loansTabContext = null; loansTabIndex = 0
        }
        loanListContext = null
    }

    fun openLoan(loan: Loan, fromMyLoans: Boolean = false) {
        currentLoan = loan
        currentLoanOriginMyLoans = fromMyLoans
        currentLoanIsMyLoan = fromMyLoans
        returnLoanState = UiState()
        if (!fromMyLoans && loan.status.equals("taken", ignoreCase = true)) {
            viewModelScope.launch {
                val myIds = runCatching { repo.getMyLoans(status = "taken") }
                    .getOrNull()?.results?.mapNotNull { it.id }?.toSet() ?: return@launch
                // Ignore a late answer if another loan has been opened meanwhile.
                if (loan.id != null && loan.id in myIds && currentLoan?.id == loan.id) currentLoanIsMyLoan = true
            }
        }
    }

    // Open the active (TAKEN) loan that contains this barcode. LoanInfo carries no loan id, so
    // page through the taken loans and match on the barcode code; onFound navigates to the detail.
    fun openLoanForBarcode(code: String, onFound: () -> Unit) = viewModelScope.launch {
        loanLookupState = UiState(isLoading = true)
        val match = runCatching {
            var resp = repo.getLoans(status = "taken", limit = 50, offset = 0)
            var found = resp.results.firstOrNull { code in it.barcodes }
            while (found == null && resp.next != null) {
                resp = repo.getLoansPage(resp.next!!)
                found = resp.results.firstOrNull { code in it.barcodes }
            }
            found
        }.getOrElse {
            loanLookupState = UiState(error = it.toUserMessage())
            return@launch
        }
        if (match == null) {
            loanLookupState = UiState(error = "No active loan found for this barcode.")
        } else {
            clearLoanListContext()
            openLoan(match, fromMyLoans = false)
            loanLookupState = UiState(data = Unit)
            onFound()
        }
    }

    fun resetLoanLookupState() { loanLookupState = UiState() }

    fun returnCurrentLoan() = viewModelScope.launch {
        val loan = currentLoan ?: return@launch
        val id = loan.id ?: return@launch
        val url = if (currentLoanIsMyLoan) ApiClient.getMyLoanUrl(id) else ApiClient.getLoanUrl(id)
        returnLoanState = UiState(isLoading = true)
        runCatching { repo.returnLoan(url) }
            .onSuccess {
                returnLoanState = UiState(data = it)
                currentLoan = it
                // Keep the per-tab snapshot in sync with the returned loan.
                if (currentLoanOriginMyLoans) myLoansTabLoan = it else loansTabLoan = it
                refreshMyLoans()
                refreshLoans()
            }
            .onFailure { returnLoanState = UiState(error = it.toUserMessage()) }
    }

    fun resetReturnLoanState() { returnLoanState = UiState() }

    fun previewLoan(returnDate: String?, description: String?) = viewModelScope.launch {
        loanConflictMessage = null
        loanState = UiState(isLoading = true)
        runCatching { repo.loanBarcodes(selectedBarcodes.toList(), returnDate, description, preview = true) }
            .onSuccess { loanState = UiState(data = it) }
            .onFailure { loanState = UiState(error = it.localizedMessage) }
    }

    fun confirmLoan(returnDate: String?, description: String?) = viewModelScope.launch {
        if (loanForPersonUnresolved) return@launch
        val codesToLoan = loanState.data?.items?.map { it.code }
            ?.takeIf { it.isNotEmpty() }
            ?: selectedBarcodes.toList()
        // Only privileged users may loan on behalf of another person; the backend enforces this too.
        val personId = if (isPrivileged) loanForPersonId() else null
        val forOther = personId != null &&
            !loanForSelectedPerson?.nickname.equals(username, ignoreCase = true)
        loanConflictMessage = null
        loanState = UiState(isLoading = true)
        runCatching { repo.loanBarcodes(codesToLoan, returnDate, description, preview = false, person = personId) }
            .onSuccess {
                lastLoanForOther = forOther
                loanState = UiState(data = it)
                if (it.message?.contains("created") == true) {
                    selectedBarcodes = emptySet()
                    selectedBarcodeDetails = emptyMap()
                    resetLoanForPerson()
                    loadBarcodes()
                    refreshMyLoans()
                    refreshLoans()
                }
            }
            .onFailure { e ->
                if (e is retrofit2.HttpException && e.code() == 400) {
                    loanConflictMessage = "Availability changed — preview has been updated."
                    runCatching { repo.loanBarcodes(selectedBarcodes.toList(), returnDate, description, preview = true) }
                        .onSuccess { loanState = UiState(data = it) }
                        .onFailure { loanState = UiState(error = it.toUserMessage()) }
                } else {
                    loanState = UiState(error = e.toUserMessage())
                }
            }
    }
}

private fun Throwable.toUserMessage(): String {
    if (this !is retrofit2.HttpException) return localizedMessage ?: toString()
    return try {
        val body = response()?.errorBody()?.string() ?: return "HTTP ${code()}"
        val type = object : com.google.gson.reflect.TypeToken<Map<String, Any>>() {}.type
        val map: Map<String, Any> = com.google.gson.Gson().fromJson(body, type)
        map.values.flatMap { value ->
            @Suppress("UNCHECKED_CAST")
            when (value) {
                is List<*> -> value.filterIsInstance<String>()
                is String -> listOf(value)
                else -> emptyList()
            }
        }.firstOrNull() ?: "HTTP ${code()}"
    } catch (_: Exception) {
        localizedMessage ?: "HTTP ${code()}"
    }
}

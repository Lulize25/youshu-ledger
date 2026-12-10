package com.youshu.ledger.ui.record

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.youshu.ledger.data.AppContainer
import com.youshu.ledger.data.local.entity.AccountEntity
import com.youshu.ledger.data.local.entity.AttachmentEntity
import com.youshu.ledger.data.local.entity.CategoryEntity
import com.youshu.ledger.data.local.entity.CategoryType
import com.youshu.ledger.data.local.entity.RefundRecordEntity
import com.youshu.ledger.data.local.entity.TransactionEntity
import com.youshu.ledger.data.local.entity.TxnType
import com.youshu.ledger.data.local.entity.TransactionWithDetails
import com.youshu.ledger.domain.util.currentMinuteOfDay
import com.youshu.ledger.domain.util.todayMillis
import com.youshu.ledger.ui.common.AmountInputState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

data class RecordUiState(
    val loading: Boolean = true,
    val editingId: Long? = null,
    val bookId: Long = 0,
    val type: TxnType = TxnType.EXPENSE,
    val businessDate: Long = todayMillis(),
    /** 当天分钟数（0~1439），-1 = 未记录时间 */
    val timeOfDay: Int = -1,
    val project: String = "",
    val note: String = "",
    val categoryId: Long? = null,
    val accountId: Long? = null,
    val toAccountId: Long? = null,
    val feeFen: Long = 0,
    /** 手续费方向：false = 支出（从转出账户扣），true = 收入（返现到转出账户）；存库 fee 带符号（收入为负） */
    val feeIncome: Boolean = false,
    /** 手续费开关（仅转账）：关闭时不保存手续费 */
    val feeEnabled: Boolean = false,
    val refunds: List<RefundRecordEntity> = emptyList(),
    val attachments: List<AttachmentEntity> = emptyList(),
    val accounts: List<AccountEntity> = emptyList(),
    val categories: List<CategoryEntity> = emptyList(),
    /** 条目组：当前流水的组号（null = 未入组；组号 = 组内首条流水 id） */
    val groupId: Long? = null,
    /** 新建当前流水时已建立的关联组，供当前流水稍后保存时加入。 */
    val pendingGroupId: Long? = null,
    val groupTransactions: List<TransactionEntity> = emptyList(),
    /** 可加入本组的候选流水（含主流水页所需的退款、附件详情） */
    val linkCandidates: List<TransactionWithDetails> = emptyList(),
    val candidateFilters: com.youshu.ledger.ui.txns.TxnFilters = com.youshu.ledger.ui.txns.TxnFilters(),
    /** 新建流水尚未落库时暂存的成员，保存当前流水后再正式入组。 */
    val pendingExpenseLinks: List<TransactionEntity> = emptyList(),
    val saving: Boolean = false,
    val message: String? = null,
) {
    val editing: Boolean get() = editingId != null

    val visibleAccounts: List<AccountEntity> get() = accounts.filter { !it.archived }

    /** 分类两层树（当前类型） */
    val categoryTree: List<Pair<CategoryEntity, List<CategoryEntity>>>
        get() {
            val type = when (type) {
                TxnType.EXPENSE -> CategoryType.EXPENSE
                TxnType.INCOME -> CategoryType.INCOME
                TxnType.TRANSFER -> return emptyList()
            }
            val ofType = categories.filter { it.type == type }.sortedBy { it.sortOrder }
            return ofType.filter { it.parentId == null }
                .map { root -> root to ofType.filter { it.parentId == root.id } }
        }

    /** 按关键字过滤分类树（搜索用）：命中根或子分类即保留 */
    fun filteredCategoryTree(keyword: String): List<Pair<CategoryEntity, List<CategoryEntity>>> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return categoryTree
        return categoryTree.mapNotNull { (root, children) ->
            val matchedChildren = children.filter { it.name.contains(kw, ignoreCase = true) }
            when {
                root.name.contains(kw, ignoreCase = true) -> root to children
                matchedChildren.isNotEmpty() -> root to matchedChildren
                else -> null
            }
        }
    }

    val refundSum: Long get() = refunds.sumOf { it.amount }

    fun validate(amountFen: Long?): String? = when {
        amountFen == null || amountFen == 0L -> "请输入金额"
        type == TxnType.TRANSFER && accountId == null -> "请选择转出账户"
        type == TxnType.TRANSFER && toAccountId == null -> "请选择转入账户"
        type == TxnType.TRANSFER && accountId == toAccountId -> "转出与转入账户不能相同"
        type != TxnType.TRANSFER && accountId == null -> "请选择账户"
        type != TxnType.TRANSFER && categoryId == null -> "请选择分类"
        else -> null
    }
}

/**
 * 未保存流水的草稿：写入 SavedStateHandle，进程被系统杀死后重建也能恢复。
 * 仅在「新建流水」时生效；编辑已有流水不写草稿。
 */
@Serializable
data class RecordDraft(
    val type: String = "EXPENSE",
    val businessDate: Long = 0,
    val timeOfDay: Int = -1,
    val project: String = "",
    val note: String = "",
    val categoryId: Long? = null,
    val accountId: Long? = null,
    val toAccountId: Long? = null,
    val feeFen: Long = 0,
    /** 手续费方向：false = 支出（从转出账户扣），true = 收入（返现到转出账户）；存库 fee 带符号（收入为负） */
    val feeIncome: Boolean = false,
    /** 手续费开关（仅转账） */
    val feeEnabled: Boolean = false,
    val amountText: String = "",
    val pendingExpenseLinkIds: List<Long> = emptyList(),
    val pendingGroupId: Long? = null,
)

/**
 * 记一笔 / 编辑流水 ViewModel。
 * 退款、报销、收回「发生即计入余额」（见 BalanceCalculator）；
 * 因此这些操作要求流水已保存——未保存时先自动保存再追加记录。
 *
 * 草稿持久化：新建模式下的任何修改都会写入 SavedStateHandle，
 * 与应用切后台 / 系统回收进程后回来，表单原样恢复；保存成功后清除。
 */
class RecordViewModel(
    private val container: AppContainer,
    private val appContext: Context,
    private val txnId: Long?,
    private val handle: SavedStateHandle,
) : ViewModel() {

    private val bookRepo = container.bookRepository
    private val txnRepo = container.transactionRepository
    private val accountRepo = container.accountRepository
    private val categoryRepo = container.categoryRepository

    private val _ui = MutableStateFlow(RecordUiState())
    val ui: StateFlow<RecordUiState> = _ui

    /** 金额输入（分） */
    val amountInput = AmountInputState()

    /** 冷启动恢复的草稿金额文本（Compose 层取一次作为初始值） */
    val restoredAmountText: String? = draftOrNull()?.amountText?.takeIf { it.isNotEmpty() }

    private var loadedTxn: TransactionEntity? = null

    private fun draftOrNull(): RecordDraft? =
        if (txnId != null) null
        else handle.get<String>(KEY_DRAFT)?.let {
            runCatching { Json.decodeFromString<RecordDraft>(it) }.getOrNull()
        }

    init {
        viewModelScope.launch {
            val book = bookRepo.currentBook.filterNotNull().first()
            val accounts = accountRepo.getByBook(book.id)
            val categories = categoryRepo.getAll()
            val draft = draftOrNull()
            var state = _ui.value.copy(
                loading = false,
                bookId = book.id,
                accounts = accounts,
                categories = categories,
                accountId = accounts.firstOrNull { !it.archived }?.id,
            )
            if (txnId != null) {
                txnRepo.getWithDetails(txnId)?.let { detail ->
                    loadedTxn = detail.transaction
                    amountInput.clear()
                    // 初始金额回填到键盘输入
                    val initialAmount = if (detail.transaction.amount % 100 == 0L) {
                        "${detail.transaction.amount / 100}"
                    } else {
                        String.format("%.2f", detail.transaction.amount / 100.0)
                    }
                    initialAmount.forEach { amountInput.append(it) }
                    state = state.copy(
                        editingId = txnId,
                        type = detail.transaction.type,
                        businessDate = detail.transaction.businessDate,
                        timeOfDay = detail.transaction.timeOfDay,
                        project = detail.transaction.project,
                        note = detail.transaction.note,
                        categoryId = detail.transaction.categoryId,
                        accountId = detail.transaction.accountId,
                        toAccountId = detail.transaction.toAccountId,
                        feeFen = kotlin.math.abs(detail.transaction.fee),
                        feeIncome = detail.transaction.fee < 0,
                        feeEnabled = detail.transaction.fee != 0L,
                        refunds = detail.refunds,
                        attachments = detail.attachments,
                    )
                }
            } else if (draft != null) {
                // 恢复草稿：账户/分类若已不存在则回退默认，避免悬空 id
                val restoredType = draft.type.let { name ->
                    TxnType.entries.firstOrNull { it.name == name } ?: TxnType.EXPENSE
                }
                state = state.copy(
                    type = restoredType,
                    businessDate = if (draft.businessDate > 0) draft.businessDate else todayMillis(),
                    timeOfDay = if (draft.timeOfDay >= 0) draft.timeOfDay else currentMinuteOfDay(),
                    project = draft.project,
                    note = draft.note,
                    categoryId = draft.categoryId
                        ?.takeIf { id -> categories.any { it.id == id } },
                    accountId = draft.accountId
                        ?.takeIf { id -> accounts.any { it.id == id } }
                        ?: state.accountId,
                    toAccountId = draft.toAccountId
                        ?.takeIf { id -> accounts.any { it.id == id } },
                    feeFen = draft.feeFen,
                    feeIncome = draft.feeIncome,
                    feeEnabled = draft.feeEnabled,
                    pendingExpenseLinks = draft.pendingExpenseLinkIds.mapNotNull { txnRepo.getTransaction(it) },
                    pendingGroupId = draft.pendingGroupId,
                )
                draft.amountText.forEach { amountInput.append(it) }
            } else {
                // 全新记账：默认时间为此刻
                state = state.copy(timeOfDay = currentMinuteOfDay())
            }
            _ui.value = state
            // 编辑任意组员时都立即载入整组条目，保证开关和关联列表在每一条上保持一致。
            if (txnId != null && state.editingId != null) reloadDetails()
        }
    }

    /** 把当前表单写入 SavedStateHandle 草稿（新建模式） */
    fun persistDraft() {
        if (txnId != null) return
        val s = _ui.value
        if (s.loading) return
        handle[KEY_DRAFT] = Json.encodeToString(
            RecordDraft(
                type = s.type.name,
                businessDate = s.businessDate,
                timeOfDay = s.timeOfDay,
                project = s.project,
                note = s.note,
                categoryId = s.categoryId,
                accountId = s.accountId,
                toAccountId = s.toAccountId,
                feeFen = s.feeFen,
                feeIncome = s.feeIncome,
                feeEnabled = s.feeEnabled,
                amountText = amountInput.text,
                pendingExpenseLinkIds = s.pendingExpenseLinks.map { it.id },
                pendingGroupId = s.pendingGroupId,
            ),
        )
    }

    private fun clearDraft() {
        if (txnId == null) handle.remove<String>(KEY_DRAFT)
    }

    fun update(transform: (RecordUiState) -> RecordUiState) {
        _ui.value = transform(_ui.value)
        persistDraft()
    }

    fun updateCandidateFilters(filters: com.youshu.ledger.ui.txns.TxnFilters) {
        _ui.value = _ui.value.copy(candidateFilters = filters)
    }

    fun removePendingExpense(txnId: Long) {
        viewModelScope.launch {
            txnRepo.setTxnGroup(txnId, null)
            val remaining = _ui.value.pendingExpenseLinks.filterNot { it.id == txnId }
            val gid = _ui.value.pendingGroupId
            val members = gid?.let { txnRepo.getGroupTransactions(it) }.orEmpty()
            _ui.value = _ui.value.copy(
                pendingExpenseLinks = remaining,
                pendingGroupId = gid.takeIf { members.isNotEmpty() },
                groupId = gid.takeIf { members.isNotEmpty() },
                groupTransactions = members,
            )
            persistDraft()
        }
    }

    /** 切换类型时清空分类（收入/支出分类树不同） */
    fun setType(type: TxnType) {
        if (type == _ui.value.type) return
        _ui.value = _ui.value.copy(type = type, categoryId = null, toAccountId = null, feeFen = 0, feeIncome = false, feeEnabled = false)
        persistDraft()
    }

    /** 在记一笔页直接新增分类（根或某根分类下的子分类），创建后自动选中 */
    fun createCategory(name: String, parentId: Long?, type: CategoryType, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            if (name.isBlank()) {
                onResult("请输入分类名称")
                return@launch
            }
            val bookId = _ui.value.bookId
            val all = categoryRepo.getAll()
            val ofType = all.filter { it.type == type }
            // 只支持两级：父分类必须是根分类（防止任何入口造出第三级）
            if (parentId != null) {
                val parent = ofType.firstOrNull { it.id == parentId }
                if (parent == null) {
                    onResult("父分类不存在")
                    return@launch
                }
                if (parent.parentId != null) {
                    onResult("分类最多支持两级（一级分类 · 二级分类）")
                    return@launch
                }
            }
            val sortOrder = (ofType.maxOfOrNull { it.sortOrder } ?: -1) + 1
            val trimmed = name.trim()
            val id = categoryRepo.upsert(
                CategoryEntity(
                    bookId = bookId,
                    type = type,
                    parentId = parentId?.takeIf { pid -> ofType.any { it.id == pid } },
                    name = trimmed,
                    sortOrder = sortOrder,
                    color = com.youshu.ledger.ui.common.accountIconColor(trimmed),
                    iconText = trimmed.take(2),
                ),
            )
            _ui.value = _ui.value.copy(
                categories = categoryRepo.getAll(),
                categoryId = id,
            )
            persistDraft()
            onResult(null)
        }
    }

    /** 保存（新建或更新）。返回错误信息，null 表示成功。 */
    suspend fun save(): String? {
        val s = _ui.value
        val err = s.validate(amountInput.toFen())
        if (err != null) return err
        val amount = amountInput.toFen() ?: return "请输入金额"
        val now = System.currentTimeMillis()
        val base = loadedTxn
        val entity = TransactionEntity(
            id = base?.id ?: 0,
            bookId = s.bookId,
            type = s.type,
            amount = amount,
            businessDate = s.businessDate,
            timeOfDay = s.timeOfDay,
            createdAt = base?.createdAt ?: now,
            note = s.note.trim(),
            project = s.project.trim(),
            categoryId = if (s.type == TxnType.TRANSFER) null else s.categoryId,
            accountId = s.accountId ?: return "请选择账户",
            toAccountId = if (s.type == TxnType.TRANSFER) s.toAccountId else null,
            fee = if (s.type == TxnType.TRANSFER && s.feeEnabled) {
                if (s.feeIncome) -s.feeFen else s.feeFen
            } else 0,
            groupId = base?.groupId ?: s.pendingGroupId,
        )
        _ui.value = s.copy(saving = true)
        return try {
            if (base == null) {
                val id = txnRepo.createTransaction(entity)
                loadedTxn = entity.copy(id = id)
                _ui.value = _ui.value.copy(editingId = id, saving = false)
                if (entity.groupId != null) reloadDetails()
                clearDraft()
            } else {
                txnRepo.updateTransaction(entity)
                loadedTxn = entity
                _ui.value = _ui.value.copy(saving = false)
            }
            null
        } catch (e: Exception) {
            _ui.value = _ui.value.copy(saving = false)
            "保存失败：${e.message}"
        }
    }

    /** 确保流水已保存（添加退款/报销/附件前调用），返回流水 id 或 null（校验失败） */
    private suspend fun ensureSaved(): Long? {
        _ui.value.validate(amountInput.toFen())?.let { return null }
        val id = _ui.value.editingId
        if (id != null) return id
        return if (save() == null) _ui.value.editingId else null
    }

    fun addRefund(
        amount: Long,
        refundAccountId: Long,
        timeMillis: Long,
        note: String,
        onResult: (String?) -> Unit,
    ) {
        viewModelScope.launch {
            val id = ensureSaved() ?: run { onResult("请先完成必填项并保存"); return@launch }
            txnRepo.addRefund(id, amount, refundAccountId, timeMillis, note)
            reloadDetails()
            onResult(null)
        }
    }

    fun deleteRefund(record: RefundRecordEntity) {
        viewModelScope.launch {
            txnRepo.deleteRefund(record)
            reloadDetails()
        }
    }

    /** 确保当前流水已入组（组号 = 自身 id，成为组头），返回组号；流水未保存返回 null */
    private suspend fun ensureGroup(): Long? {
        val txn = loadedTxn ?: return null
        val existing = txn.groupId
        if (existing != null) return existing
        val gid = txnRepo.createGroup(txn)
        loadedTxn = txn.copy(groupId = gid)
        _ui.value = _ui.value.copy(groupId = gid)
        return gid
    }

    /** 加载可加入本组的流水候选（打开选择对话框时调用；会先自动保存新建流水并建组） */
    fun loadLinkCandidates(onLoaded: (String?) -> Unit = {}) {
        viewModelScope.launch {
            val s = _ui.value
            val id = s.editingId ?: -1L
            val gid = s.groupId ?: s.pendingGroupId ?: s.editingId ?: -1L
            runCatching {
                txnRepo.getGroupCandidates(s.bookId, id, gid).filterNot { d ->
                    s.pendingExpenseLinks.any { it.id == d.transaction.id }
                }
            }.onSuccess {
                val groupId = _ui.value.pendingGroupId ?: _ui.value.groupId
                _ui.value = _ui.value.copy(
                    linkCandidates = it,
                    groupTransactions = groupId?.let { gid -> txnRepo.getGroupTransactions(gid) } ?: _ui.value.groupTransactions,
                )
                onLoaded(null)
            }.onFailure { onLoaded("读取可添加流水失败：${it.message}") }
        }
    }

    /** 把一条已有流水挂入本组（组内条目等价可见） */
    fun linkExpenseToGroup(txnId: Long, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            if (_ui.value.editingId == null) {
                val selected = _ui.value.linkCandidates.firstOrNull { it.transaction.id == txnId }?.transaction
                    ?: run { onResult("找不到所选流水"); return@launch }
                val gid = _ui.value.pendingGroupId ?: selected.groupId ?: txnRepo.createGroup(selected)
                if (selected.groupId != gid) txnRepo.setTxnGroup(selected.id, gid)
                _ui.value = _ui.value.copy(
                    pendingGroupId = gid,
                    groupId = gid,
                    pendingExpenseLinks = (_ui.value.pendingExpenseLinks.filterNot { it.id == txnId } + selected),
                    groupTransactions = txnRepo.getGroupTransactions(gid),
                )
                persistDraft()
                onResult(null)
                return@launch
            }
            val gid = ensureGroup() ?: run { onResult("请先保存流水"); return@launch }
            txnRepo.setTxnGroup(txnId, gid)
            reloadDetails()
            onResult(null)
        }
    }

    /** 把一条流水移出本组 */
    fun unlinkExpenseFromGroup(txnId: Long) {
        viewModelScope.launch {
            txnRepo.setTxnGroup(txnId, null)
            reloadDetails()
        }
    }

    /** 从相册/相机复制图片到 filesDir/attachments/{txnId}/ 并登记附件 */
    fun addAttachments(uris: List<Uri>, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            val id = ensureSaved() ?: run { onResult("请先完成必填项并保存"); return@launch }
            runCatching {
                withContext(Dispatchers.IO) {
                    val dir = File(container.filesDir, "attachments/$id")
                    dir.mkdirs()
                    uris.forEach { uri ->
                        val target = File(dir, "${UUID.randomUUID()}.jpg")
                        appContext.contentResolver.openInputStream(uri)?.use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        } ?: error("无法读取所选图片")
                        val rel = "attachments/$id/${target.name}"
                        txnRepo.addAttachment(id, rel)
                    }
                }
            }.onSuccess { reloadDetails(); onResult(null) }
                .onFailure { onResult("附件保存失败：${it.message}") }
        }
    }

    fun addAttachmentFile(file: File, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            val id = ensureSaved() ?: run { onResult("请先完成必填项并保存"); return@launch }
            runCatching {
                withContext(Dispatchers.IO) {
                    val dir = File(container.filesDir, "attachments/$id")
                    dir.mkdirs()
                    val target = File(dir, "${UUID.randomUUID()}.jpg")
                    file.copyTo(target, overwrite = true)
                    txnRepo.addAttachment(id, "attachments/$id/${target.name}")
                }
            }.onSuccess { reloadDetails(); onResult(null) }
                .onFailure { onResult("附件保存失败：${it.message}") }
        }
    }

    fun deleteAttachment(attachment: AttachmentEntity) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                File(container.filesDir, attachment.relativePath).delete()
            }
            txnRepo.deleteAttachment(attachment)
            reloadDetails()
        }
    }

    fun deleteTxn(onDone: () -> Unit) {
        viewModelScope.launch {
            loadedTxn?.let { txnRepo.deleteTransaction(it) }
            clearDraft()
            onDone()
        }
    }

    private suspend fun reloadDetails() {
        val id = _ui.value.editingId ?: return
        txnRepo.getWithDetails(id)?.let { detail ->
            loadedTxn = detail.transaction
            // 组号 = 已入组的 groupId，未入组时以自身 id 为虚组号（便于组内查询，不写入库）
            val gid = detail.transaction.groupId ?: detail.transaction.id
            _ui.value = _ui.value.copy(
                refunds = detail.refunds,
                groupTransactions = txnRepo.getGroupTransactions(gid),
                groupId = detail.transaction.groupId,
                attachments = detail.attachments,
            )
        }
    }

    companion object {
        private const val KEY_DRAFT = "record_draft"

        fun factory(container: AppContainer, context: Context, txnId: Long?) = viewModelFactory {
            initializer {
                RecordViewModel(
                    container, context.applicationContext, txnId,
                    createSavedStateHandle(),
                )
            }
        }
    }
}

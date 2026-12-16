package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Transport / framing error from a [WatchRpcCaller] call to the phone's local LEZ indexer.
 */
class WatchRpcException(
    val kind: Kind,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {
    enum class Kind { UNREACHABLE, TOO_LARGE, BAD_REPLY, RPC_ERROR }
}

/** Strict fail-closed parse error on an indexer JSON or Borsh payload. */
class WatchParseException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Local JSON-RPC caller interface for [WatchReader].
 * Implemented by [LezReaderRpc.watchCaller] in the app (strictly `127.0.0.1`) and by fakes in JVM tests.
 */
interface WatchRpcCaller {
    /**
     * Calls [method] with [params] and a strict reply cap of [maxReplyBytes].
     * Returns `null` only when the JSON-RPC reply explicitly contains `"result": null`.
     */
    @Throws(WatchRpcException::class)
    fun call(method: String, params: JSONArray, maxReplyBytes: Int = LezReaderSettings.MAX_RPC_REPLY_BYTES): Any?
}

/**
 * Pure-JVM reader for the Watch screen: looks up LNS names, account balances, token holdings,
 * recent activity, and chain heights strictly through this phone's local LEZ indexer RPC
 * ([WatchRpcCaller]) and the node's private API ([logosHeightProvider]). No outside network.
 */
class WatchReader(
    private val rpc: WatchRpcCaller,
    private val profile: LnsNameResolver.Lez04Config,
    private val logosHeightProvider: () -> Long? = { null },
    private val deriveFn: (String) -> LnsCrypto.DerivedName = LnsCrypto::deriveName,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    sealed class WatchInput {
        data class Address(val address: String) : WatchInput()
        data class Name(val name: String) : WatchInput()
        data class Invalid(val message: String = ERR_BAD_INPUT) : WatchInput()
    }

    data class BridgeToken(
        val eth: String,
        val definition: String,
        val decimals: Int,
    )

    data class BridgeConfig(
        val tokenProgram: String,
        val tokens: List<BridgeToken>,
    )

    data class TokenHolding(
        val definition: String,
        val label: String,
        val name: String?,
        val amount: BigInteger,
        val decimals: Int,
        val formattedAmount: String,
    )

    sealed class AccountState {
        object NeverUsed : AccountState()
        data class Active(
            val nonce: Long,
            val nativeBalance: BigInteger,
            val nativeFormatted: String,
            val tokens: List<TokenHolding>,
        ) : AccountState()
    }

    data class ActivityItem(
        val hash: String,
        val label: String,
        val programId: String?,
        val feePayer: String?,
        val signedByWatched: Boolean,
        val isPrivate: Boolean,
    )

    data class LookupData(
        val query: String,
        val name: String?,
        val address: String,
        val account: AccountState,
        val activity: List<ActivityItem>,
        val hasMoreActivity: Boolean,
        val tokenProgram: String?,
        val lezBlock: Long?,
        val indexerState: String?,
        val logosHeight: Long?,
        /** Where "Show more" goes on from (see [ActivityPage.nextBefore]). */
        val activityNextBefore: Long = 0L,
        /** Set when the balance read but the activity didn't: the screen still shows the balance. */
        val activityError: String? = null,
    )

    sealed class LookupResult {
        data class Ok(val data: LookupData) : LookupResult()
        data class Error(val message: String) : LookupResult()
    }

    /** Newest first. [nextBefore]: the next older page reads the items below this index; 0 = nothing older. */
    data class ActivityPage(
        val items: List<ActivityItem>,
        val nextBefore: Long,
    ) {
        val hasMore: Boolean get() = nextBefore > 0
    }

    sealed class ActivityResult {
        data class Ok(val page: ActivityPage) : ActivityResult()
        data class Error(val message: String) : ActivityResult()
    }

    /** Full lookup of an LNS name or LEZ account address through the local indexer. */
    fun lookup(rawInput: String): LookupResult {
        val parsed = parseInput(rawInput)
        if (parsed is WatchInput.Invalid) return LookupResult.Error(parsed.message)

        val status = try {
            val rawStatus = rpc.call("getStatus", JSONArray(), MAX_REPLY_BYTES)
            LezReaderRpc.parseStatus(rawStatus) ?: return LookupResult.Error(ERR_BAD_REPLY)
        } catch (e: WatchRpcException) {
            return LookupResult.Error(errorMessageFor(e))
        }

        val logosHeight = try {
            logosHeightProvider()
        } catch (_: Exception) {
            null
        }

        val resolvedName: String?
        val address: String
        when (parsed) {
            is WatchInput.Address -> {
                resolvedName = null
                address = parsed.address
            }
            is WatchInput.Name -> {
                resolvedName = parsed.name
                if (profile.lnsRegistry.isBlank()) {
                    return LookupResult.Error("This network doesn't have an LNS registry set.")
                }
                val resolver = LnsNameResolver(
                    registry = profile.lnsRegistry,
                    rpcHost = "127.0.0.1",
                    fetcher = WatchAccountStateFetcher(rpc),
                    deriveFn = deriveFn,
                    clockMs = clockMs,
                )
                when (val res = resolver.resolve(parsed.name)) {
                    is LnsNameResolver.Resolution.NotFound -> {
                        return LookupResult.Error("No LNS name ${parsed.name}.")
                    }
                    is LnsNameResolver.Resolution.RpcError -> {
                        return LookupResult.Error(res.message.ifBlank { ERR_UNREACHABLE })
                    }
                    is LnsNameResolver.Resolution.Found -> {
                        val acct = res.account
                        if (acct.isNullOrBlank()) {
                            return LookupResult.Error("${parsed.name} has no LEZ address set.")
                        }
                        address = parseAccountAddress(acct) ?: return LookupResult.Error(ERR_BAD_REPLY)
                    }
                }
            }
            is WatchInput.Invalid -> return LookupResult.Error(parsed.message)
        }

        val bridgeInfo = resolveBridgeInfo()
        val tokenProgram = profile.tokenProgram?.takeIf { it.isNotBlank() } ?: bridgeInfo?.tokenProgram

        val rawAccount = try {
            rpc.call("getAccount", JSONArray().put(address), MAX_REPLY_BYTES)
        } catch (e: WatchRpcException) {
            return LookupResult.Error(errorMessageFor(e))
        }

        val parsedAccount = try {
            parseAccount(rawAccount, profile.nativeProgram, tokenProgram)
        } catch (_: WatchParseException) {
            return LookupResult.Error(ERR_BAD_REPLY)
        }

        val accountState = when (parsedAccount) {
            is ParsedAccount.NeverUsed -> AccountState.NeverUsed
            is ParsedAccount.Active -> {
                val tokens = resolveTokenHoldings(
                    holdings = parsedAccount.holdings,
                    tokenProgram = tokenProgram,
                    bridgeTokens = bridgeInfo?.tokens.orEmpty(),
                )
                AccountState.Active(
                    nonce = parsedAccount.nonce,
                    nativeBalance = parsedAccount.nativeBalance,
                    nativeFormatted = formatAmount(parsedAccount.nativeBalance, 0),
                    tokens = tokens,
                )
            }
        }

        // The account's nonce counts the transactions it signed, all of which are in its list: a floor for the count.
        val nonceHint = (accountState as? AccountState.Active)?.nonce ?: 0L
        val activityRes = loadActivityPage(address, before = null, tokenProgram = tokenProgram, nonceHint = nonceHint)
        val firstPage = (activityRes as? ActivityResult.Ok)?.page
        val activityError = (activityRes as? ActivityResult.Error)?.message

        return LookupResult.Ok(
            LookupData(
                query = resolvedName ?: address,
                name = resolvedName,
                address = address,
                account = accountState,
                activity = firstPage?.items.orEmpty(),
                hasMoreActivity = firstPage?.hasMore ?: false,
                tokenProgram = tokenProgram,
                lezBlock = status.indexedBlockId,
                indexerState = status.state,
                logosHeight = logosHeight,
                activityNextBefore = firstPage?.nextBefore ?: 0L,
                activityError = activityError,
            )
        )
    }

    /**
     * Reads one page of [address]'s activity, newest first: up to [PAGE_SIZE] items below index [before] of the
     * indexer's list, or below the end of the list when [before] is null.
     *
     * The indexer keeps an account's transactions oldest first and returns whole transactions; a file-storage one
     * carries its data (about 300 KB each), so 20 at once came to 4 MB. Items are read one per call, each capped at
     * [MAX_ONE_TX_REPLY_BYTES]; one over the cap shows as "Too big to show here" instead of failing the page. The end
     * of the list is found by probing from [nonceHint] (the account's nonce: a floor for the count).
     */
    fun loadActivityPage(
        address: String,
        before: Long?,
        tokenProgram: String? = null,
        nonceHint: Long = 0L,
    ): ActivityResult {
        if (before != null && before < 0) return ActivityResult.Error(ERR_BAD_REPLY)
        return try {
            val end = before ?: countTransactions(address, nonceHint)
            val items = ArrayList<ActivityItem>(PAGE_SIZE)
            var i = end - 1
            while (i >= 0 && items.size < PAGE_SIZE) {
                items += fetchOne(address, i, tokenProgram) ?: break
                i--
            }
            ActivityResult.Ok(ActivityPage(items = items, nextBefore = maxOf(0L, i + 1)))
        } catch (e: WatchRpcException) {
            ActivityResult.Error(errorMessageFor(e))
        } catch (_: WatchParseException) {
            ActivityResult.Error(ERR_BAD_REPLY)
        }
    }

    /** The item at [index] of [address]'s list, a placeholder when it's over the cap, or null past the end. */
    private fun fetchOne(address: String, index: Long, tokenProgram: String?): ActivityItem? {
        val params = JSONArray().put(address).put(index).put(1)
        val raw = try {
            rpc.call("getTransactionsByAccount", params, MAX_ONE_TX_REPLY_BYTES)
        } catch (e: WatchRpcException) {
            if (e.kind == WatchRpcException.Kind.TOO_LARGE) return tooBigItem()
            throw e
        }
        return parseActivityPage(raw, address, profile, tokenProgram).firstOrNull()
    }

    /** Whether [address]'s list has an item at [index] (an item over the cap still counts). */
    private fun hasItem(address: String, index: Long): Boolean {
        val params = JSONArray().put(address).put(index).put(1)
        val raw = try {
            rpc.call("getTransactionsByAccount", params, MAX_ONE_TX_REPLY_BYTES)
        } catch (e: WatchRpcException) {
            if (e.kind == WatchRpcException.Kind.TOO_LARGE) return true
            throw e
        }
        val arr = raw as? JSONArray ?: throw WatchParseException(ERR_BAD_REPLY)
        return arr.length() > 0
    }

    /** How many items [address]'s list has: gallop up from [nonceHint], then halve the gap. */
    internal fun countTransactions(address: String, nonceHint: Long): Long {
        var good = -1L // highest index known to exist
        if (nonceHint > 0 && hasItem(address, nonceHint - 1)) good = nonceHint - 1
        var step = 1L
        var bad: Long
        var probes = 0
        while (true) {
            if (++probes > MAX_COUNT_PROBES) throw WatchParseException(ERR_BAD_REPLY)
            val probe = good + step
            if (hasItem(address, probe)) {
                good = probe
                step *= 2
            } else {
                bad = probe
                break
            }
        }
        while (bad - good > 1) {
            if (++probes > MAX_COUNT_PROBES) throw WatchParseException(ERR_BAD_REPLY)
            val mid = good + (bad - good) / 2
            if (hasItem(address, mid)) good = mid else bad = mid
        }
        return good + 1
    }

    private fun tooBigItem() = ActivityItem(
        hash = "",
        label = "Too big to show here",
        programId = null,
        feePayer = null,
        signedByWatched = false,
        isPrivate = false,
    )

    private fun resolveBridgeInfo(): BridgeConfig? {
        val bridge = profile.bridgeProgram?.takeIf { it.isNotBlank() } ?: return null
        val cfgId = profile.configAccount?.takeIf { it.isNotBlank() }
            ?: try { bridgeConfigAddress(bridge) } catch (_: Exception) { return null }
        val raw = try {
            rpc.call("getAccount", JSONArray().put(cfgId), MAX_REPLY_BYTES)
        } catch (_: WatchRpcException) {
            return null
        } ?: return null
        return try {
            val states = extractActorStates(raw) ?: return null
            val bytes = states[bridge] ?: return null
            decodeBridgeConfig(bytes)
        } catch (_: WatchParseException) {
            null
        }
    }

    private fun resolveTokenHoldings(
        holdings: Map<String, BigInteger>,
        tokenProgram: String?,
        bridgeTokens: List<BridgeToken>,
    ): List<TokenHolding> {
        if (holdings.isEmpty() || tokenProgram.isNullOrBlank()) return emptyList()
        val bridgeByDef = bridgeTokens.associateBy { it.definition }
        val out = ArrayList<TokenHolding>(holdings.size)
        for ((defId, amount) in holdings) {
            val bridgeMeta = bridgeByDef[defId]
            val decimals = bridgeMeta?.decimals ?: 0
            val symbolFromProfile = bridgeMeta?.eth?.let { profile.symbols[it] }
            val defName = lookupDefinitionName(defId, tokenProgram)
            val label = (symbolFromProfile ?: defName ?: ("Token " + WatchText.shortId(defId))).take(48)
            val secondaryName = if (defName != null && defName != label) defName else null
            out += TokenHolding(
                definition = defId,
                label = label,
                name = secondaryName,
                amount = amount,
                decimals = decimals,
                formattedAmount = formatAmount(amount, decimals),
            )
        }
        return out
    }

    private fun lookupDefinitionName(definitionId: String, tokenProgram: String): String? {
        return try {
            val raw = rpc.call("getAccount", JSONArray().put(definitionId), MAX_REPLY_BYTES) ?: return null
            val states = extractActorStates(raw) ?: return null
            val bytes = states[tokenProgram] ?: return null
            decodeDefinitionName(bytes)
        } catch (_: Exception) {
            null
        }
    }

    internal sealed class ParsedAccount {
        object NeverUsed : ParsedAccount()
        data class Active(
            val nonce: Long,
            val nativeBalance: BigInteger,
            val holdings: Map<String, BigInteger>,
        ) : ParsedAccount()
    }

    /**
     * [LnsNameResolver.AccountStateFetcher] backed by [WatchRpcCaller]'s `getAccountView`.
     * Accepts program states encoded either as base64 text (the local indexer) or as a JSON list of
     * byte numbers (the public sequencer).
     */
    class WatchAccountStateFetcher(
        private val rpc: WatchRpcCaller,
        private val maxReplyBytes: Int = MAX_REPLY_BYTES,
    ) : LnsNameResolver.AccountStateFetcher {
        override fun fetchAccountState(accountId: String, programId: String): ByteArray? {
            val params = JSONArray().put(
                JSONObject()
                    .put("account_id", accountId)
                    .put("program_account_id", programId)
            )
            val result = try {
                rpc.call("getAccountView", params, maxReplyBytes)
            } catch (e: WatchRpcException) {
                throw IOException(errorMessageFor(e), e)
            } ?: return null
            return try {
                val states = extractActorStates(result, allowShards = true, maxStateBytes = LnsNameResolver.MAX_STATE_BYTES)
                    ?: return null
                states[programId]
            } catch (e: WatchParseException) {
                throw IOException(e.message ?: ERR_BAD_REPLY, e)
            }
        }
    }

    companion object {
        const val MAX_REPLY_BYTES = LezReaderSettings.MAX_RPC_REPLY_BYTES // 64 KiB
        /** One transaction per call; a file-storage transaction is about 300 KB. */
        const val MAX_ONE_TX_REPLY_BYTES = 2 * 1024 * 1024                // 2 MiB
        /** Calls allowed to find the end of an account's list (enough for billions of items). */
        const val MAX_COUNT_PROBES = 80
        const val STATE_CAP = 64 * 1024                                   // matches lez04.STATE_CAP
        const val MAX_STATES = 64                                         // matches lez04.MAX_STATES
        const val MAX_TOKENS = 32                                         // matches lez04.MAX_TOKENS
        const val MAX_HOLDINGS = 64                                       // matches lez04.MAX_HOLDINGS
        const val MAX_DECIMALS = 38                                       // matches lez04.MAX_DECIMALS
        const val PAGE_SIZE = 20
        const val MAX_TX_PAGE_ITEMS = 100
        const val MAX_AUTH_ACCOUNTS = 64
        const val MAX_HISTORY = 10

        const val ERR_BAD_INPUT = "That isn't an LNS name or a LEZ address."
        const val ERR_BAD_REPLY = "Can't read this answer"
        const val ERR_UNREACHABLE = "Can't reach this phone's LEZ reader."
        const val MSG_NEVER_USED = "This address has never been used."

        private const val B58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        private const val BRIDGE_CONFIG_SEED = "/RFP022/bridge/config/v1/000000/"

        private fun errorMessageFor(e: WatchRpcException): String = when (e.kind) {
            WatchRpcException.Kind.UNREACHABLE -> ERR_UNREACHABLE
            WatchRpcException.Kind.TOO_LARGE,
            WatchRpcException.Kind.BAD_REPLY,
            WatchRpcException.Kind.RPC_ERROR -> ERR_BAD_REPLY
        }

        /**
         * Parses a LEZ public account address: trims, strips optional `Public/` prefix, requires
         * 32–44 base58 characters that decode to exactly 32 bytes (same rule as `lez04.account_id`),
         * and returns its canonical base58 form; null otherwise.
         */
        fun parseAccountAddress(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || LnsUrl.hasControlOrBidi(trimmed)) return null
            val cand = if (trimmed.startsWith("Public/")) trimmed.substring("Public/".length) else trimmed
            if (cand.length !in 32..44) return null
            for (ch in cand) {
                if (B58_ALPHABET.indexOf(ch) < 0) return null
            }
            val decoded = try {
                LnsCrypto.base58Decode(cand)
            } catch (_: Exception) {
                return null
            }
            if (decoded.size != 32) return null
            return LnsCrypto.base58Encode(decoded)
        }

        /**
         * Parses an LNS name (using the existing rules in [LnsUrl] / [LnsNameResolver]).
         * Accepts plain `alice`, `@alice`, `lns://alice`, `lns:alice`, `alice.lez`.
         */
        fun parseLnsName(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 64 || LnsUrl.hasControlOrBidi(trimmed)) return null
            var cand = LnsUrl.lowercaseAscii(trimmed)
            if (cand.startsWith("lns://")) cand = cand.substring(6)
            else if (cand.startsWith("lns:")) cand = cand.substring(4)
            if (cand.startsWith("@")) cand = cand.substring(1)
            if (cand.endsWith(".lez")) cand = cand.substring(0, cand.length - 4)
            if (!LnsUrl.isValidName(cand)) return null
            return cand
        }

        /** Classifies user input as a LEZ account address, an LNS name, or invalid. */
        fun parseInput(raw: String): WatchInput {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || LnsUrl.hasControlOrBidi(trimmed)) {
                return WatchInput.Invalid(ERR_BAD_INPUT)
            }
            parseAccountAddress(trimmed)?.let { return WatchInput.Address(it) }
            parseLnsName(trimmed)?.let { return WatchInput.Name(it) }
            return WatchInput.Invalid(ERR_BAD_INPUT)
        }

        /**
         * Parses one program's state value from `actor_states`: accepts either base64 text
         * (as returned by the local LEZ indexer) or a JSON array of byte integers 0..255
         * (as returned by the public sequencer). Fail-closed on anything else or over [maxBytes].
         */
        fun parseStateBytes(value: Any?, maxBytes: Int = STATE_CAP): ByteArray = when (value) {
            is String -> {
                if (value.isEmpty()) {
                    ByteArray(0)
                } else {
                    val maxEncodedLen = ((maxBytes + 2) / 3) * 4
                    if (value.length > maxEncodedLen) {
                        throw WatchParseException(ERR_BAD_REPLY)
                    }
                    for (ch in value) {
                        val ok = (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '+' || ch == '/' || ch == '='
                        if (!ok) throw WatchParseException(ERR_BAD_REPLY)
                    }
                    val bytes = try {
                        Base64.getDecoder().decode(value)
                    } catch (e: IllegalArgumentException) {
                        throw WatchParseException(ERR_BAD_REPLY, e)
                    }
                    if (bytes.size > maxBytes) throw WatchParseException(ERR_BAD_REPLY)
                    bytes
                }
            }
            is JSONArray -> {
                val len = value.length()
                if (len > maxBytes) throw WatchParseException(ERR_BAD_REPLY)
                val out = ByteArray(len)
                for (i in 0 until len) {
                    val elem = value.get(i)
                    if (elem !is Int && elem !is Long) throw WatchParseException(ERR_BAD_REPLY)
                    val v = (elem as Number).toLong()
                    if (v !in 0L..255L) throw WatchParseException(ERR_BAD_REPLY)
                    out[i] = v.toByte()
                }
                out
            }
            else -> throw WatchParseException(ERR_BAD_REPLY)
        }

        /** Extracts `{programId: bytes}` from a `getAccount` or `getAccountView` result object. */
        internal fun extractActorStates(
            result: Any?,
            allowShards: Boolean = false,
            maxStateBytes: Int = STATE_CAP,
        ): Map<String, ByteArray>? {
            if (result == null || result === JSONObject.NULL) return null
            val obj = result as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
            val dataAny = obj.opt("data")
            if (dataAny == null || dataAny === JSONObject.NULL) {
                if (allowShards) return null
                throw WatchParseException(ERR_BAD_REPLY)
            }
            val data = dataAny as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
            val rawStatesAny = when {
                data.has("actor_states") && !data.isNull("actor_states") -> data.opt("actor_states")
                allowShards && data.has("shards") && !data.isNull("shards") -> data.opt("shards")
                else -> null
            }
            if (rawStatesAny == null) {
                if (allowShards) return null
                throw WatchParseException(ERR_BAD_REPLY)
            }
            val rawStates = rawStatesAny as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
            if (rawStates.length() > MAX_STATES) throw WatchParseException(ERR_BAD_REPLY)
            val out = LinkedHashMap<String, ByteArray>(rawStates.length())
            val keys = rawStates.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k.length > 64) throw WatchParseException(ERR_BAD_REPLY)
                out[k] = parseStateBytes(rawStates.get(k), maxStateBytes)
            }
            return out
        }

        /**
         * Strictly parses a `getAccount` result: `null` → [ParsedAccount.NeverUsed]; otherwise
         * validates `nonce`, `data.actor_states`, native balance (`<= 16` bytes unsigned LE),
         * and optional token holdings under [tokenProgram].
         */
        internal fun parseAccount(
            result: Any?,
            nativeProgram: String,
            tokenProgram: String? = null,
        ): ParsedAccount {
            if (result == null || result === JSONObject.NULL) return ParsedAccount.NeverUsed
            val obj = result as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
            if (!obj.has("nonce") || obj.isNull("nonce")) throw WatchParseException(ERR_BAD_REPLY)
            val rawNonce = obj.get("nonce")
            if (rawNonce !is Int && rawNonce !is Long) throw WatchParseException(ERR_BAD_REPLY)
            val nonce = (rawNonce as Number).toLong()
            if (nonce < 0L) throw WatchParseException(ERR_BAD_REPLY)

            val states = extractActorStates(obj, allowShards = false, maxStateBytes = STATE_CAP)
                ?: throw WatchParseException(ERR_BAD_REPLY)
            val nativeBytes = states[nativeProgram] ?: ByteArray(0)
            if (nativeBytes.size > 16) throw WatchParseException(ERR_BAD_REPLY)
            val nativeBalance = decodeUnsignedLittleEndian(nativeBytes)

            val holdings = if (!tokenProgram.isNullOrBlank()) {
                decodeHoldings(states[tokenProgram] ?: ByteArray(0))
            } else {
                emptyMap()
            }
            return ParsedAccount.Active(nonce = nonce, nativeBalance = nativeBalance, holdings = holdings)
        }

        /** Unsigned little-endian integer (at most 16 bytes for native/u128 values). */
        fun decodeUnsignedLittleEndian(bytes: ByteArray): BigInteger {
            if (bytes.isEmpty()) return BigInteger.ZERO
            val be = ByteArray(bytes.size)
            for (i in bytes.indices) {
                be[i] = bytes[bytes.size - 1 - i]
            }
            return BigInteger(1, be)
        }

        /** Bridge Config PDA derived from [bridgeProgram] (matches `lez04.config_address`). */
        fun bridgeConfigAddress(bridgeProgram: String): String =
            LnsCrypto.pda(bridgeProgram, BRIDGE_CONFIG_SEED.toByteArray(StandardCharsets.US_ASCII))

        /**
         * Decodes the bridge Config account state (fail-closed port of `lez04.decode_config`).
         */
        fun decodeBridgeConfig(bytes: ByteArray): BridgeConfig = try {
            val r = BorshReader(bytes)
            r.take(32); r.take(20); r.u64(); r.take(32); r.take(32) // cfg_id, vault, evm chain, lez chain, zone
            val tokenProgram = r.accountId()
            r.accountId() // admin
            r.option { r.accountId() } // pending admin
            r.accountId(); r.accountId() // freezer, attestor
            repeat(2) {
                if (r.u8() > 1) throw IllegalArgumentException("bad flag")
            }
            val tokenCount = r.count(MAX_TOKENS)
            val tokens = ArrayList<BridgeToken>(tokenCount)
            repeat(tokenCount) {
                val eth = "0x" + LnsCrypto.toHex(r.take(20))
                val definition = r.accountId()
                val decimals = r.u8()
                if (decimals > MAX_DECIMALS) throw IllegalArgumentException("decimals out of range")
                repeat(r.count(4096)) { r.u128() }
                repeat(2) {
                    repeat(r.count(1 shl 20)) { r.u64() }
                }
                r.u128(); r.u128()
                repeat(3) {
                    if (r.u8() > 1) throw IllegalArgumentException("bad flag")
                }
                tokens += BridgeToken(eth = eth, definition = definition, decimals = decimals)
            }
            r.option { r.accountId(); r.take(32); r.u64() } // root source
            r.u128()
            r.done()
            BridgeConfig(tokenProgram = tokenProgram, tokens = tokens)
        } catch (e: IllegalArgumentException) {
            throw WatchParseException(ERR_BAD_REPLY, e)
        }

        /**
         * Decodes an account's token holdings under the token program (fail-closed port of
         * `lez04.decode_holdings` with the same [MAX_HOLDINGS] cap).
         */
        fun decodeHoldings(bytes: ByteArray): Map<String, BigInteger> {
            if (bytes.isEmpty()) return emptyMap()
            return try {
                val r = BorshReader(bytes)
                val tag = r.u8()
                if (tag == 1) return emptyMap() // a definition, not a holder
                if (tag != 0) throw IllegalArgumentException("bad token state")
                val count = r.count(MAX_HOLDINGS)
                val out = LinkedHashMap<String, BigInteger>(count)
                repeat(count) {
                    val defId = r.accountId()
                    val amt = r.u128()
                    out[defId] = (out[defId] ?: BigInteger.ZERO) + amt
                }
                r.done()
                out
            } catch (e: IllegalArgumentException) {
                throw WatchParseException(ERR_BAD_REPLY, e)
            }
        }

        /**
         * Decodes a fungible token definition's own name (plain, cleaned, at most 48 chars), or null.
         * Port of `lez04.decode_definition_name`.
         */
        fun decodeDefinitionName(bytes: ByteArray): String? {
            return try {
                val r = BorshReader(bytes)
                if (r.u8() != 1 || r.u8() != 0) return null // TokenState::Definition(Fungible)
                val raw = r.take(r.count(256))
                val text = String(raw, StandardCharsets.UTF_8)
                cleanPrintable(text, 48).ifEmpty { null }
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        /** Formats an integer [amount] with [decimals] decimals using pure integer arithmetic (matches `lez04.shown`). */
        fun formatAmount(amount: BigInteger, decimals: Int = 0): String {
            require(amount >= BigInteger.ZERO && decimals in 0..MAX_DECIMALS) { "invalid amount or decimals" }
            if (decimals == 0) return formatWholeWithCommas(amount.toString())
            val divisor = BigInteger.TEN.pow(decimals)
            val qr = amount.divideAndRemainder(divisor)
            val whole = formatWholeWithCommas(qr[0].toString())
            val frac = qr[1].toString().padStart(decimals, '0').trimEnd('0')
            return if (frac.isEmpty()) whole else "$whole.$frac"
        }

        private fun formatWholeWithCommas(digits: String): String {
            if (digits.length <= 3) return digits
            val sb = StringBuilder(digits.length + digits.length / 3)
            val firstGroup = digits.length % 3
            var i = 0
            if (firstGroup > 0) {
                sb.append(digits, 0, firstGroup)
                i = firstGroup
            }
            while (i < digits.length) {
                if (sb.isNotEmpty()) sb.append(',')
                sb.append(digits, i, i + 3)
                i += 3
            }
            return sb.toString()
        }

        /** Cleans untrusted token/chain text to printable characters, capped to [maxChars] and trimmed. */
        internal fun cleanPrintable(text: String, maxChars: Int): String {
            val sb = StringBuilder()
            for (ch in text) {
                if (sb.length >= maxChars) break
                if (isSafePrintable(ch)) sb.append(ch)
            }
            return sb.toString().trim()
        }

        private fun isSafePrintable(ch: Char): Boolean {
            if (LnsUrl.isBidiOrControl(ch) || Character.isISOControl(ch)) return false
            val type = Character.getType(ch)
            if (type == Character.CONTROL.toInt() ||
                type == Character.FORMAT.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                type == Character.PRIVATE_USE.toInt() ||
                type == Character.SURROGATE.toInt() ||
                type == Character.UNASSIGNED.toInt()
            ) {
                return false
            }
            return true
        }

        /** Human-readable label for a called program id using the active network profile. */
        fun programLabel(
            programId: String,
            profile: LnsNameResolver.Lez04Config,
            tokenProgram: String? = null,
        ): String = when {
            programId == profile.nativeProgram -> "Transfer"
            profile.lnsRegistry.isNotEmpty() && programId == profile.lnsRegistry -> "LNS names"
            !profile.deedNftProgram.isNullOrEmpty() && programId == profile.deedNftProgram -> "Name NFT"
            !tokenProgram.isNullOrEmpty() && programId == tokenProgram -> "Tokens"
            programId in profile.lezChunkPrograms -> "File storage"
            else -> WatchText.shortId(programId)
        }

        /** Strictly parses a `getTransactionsByAccount` page reply. */
        fun parseActivityPage(
            result: Any?,
            watchedAddress: String,
            profile: LnsNameResolver.Lez04Config,
            tokenProgram: String? = null,
        ): List<ActivityItem> {
            val arr = result as? JSONArray ?: throw WatchParseException(ERR_BAD_REPLY)
            if (arr.length() > MAX_TX_PAGE_ITEMS) throw WatchParseException(ERR_BAD_REPLY)
            val out = ArrayList<ActivityItem>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.opt(i) as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
                val hasPublic = item.has("Public") && !item.isNull("Public")
                val hasPrivate = item.has("Private") && !item.isNull("Private")
                if (hasPublic == hasPrivate) throw WatchParseException(ERR_BAD_REPLY)
                if (hasPublic) {
                    val pub = item.opt("Public") as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
                    val hash = requireSafeString(pub.opt("hash"), 128)
                    val msg = pub.opt("message") as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
                    val root = msg.opt("root") as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
                    val to = root.opt("to") as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
                    val programId = requireSafeString(to.opt("program_account_id"), 64)
                    val feePayer = if (msg.has("fee") && !msg.isNull("fee")) {
                        val fee = msg.opt("fee") as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
                        if (fee.has("payer") && !fee.isNull("payer")) requireSafeString(fee.opt("payer"), 64) else null
                    } else null
                    var signedByWatched = false
                    if (msg.has("public_context") && !msg.isNull("public_context")) {
                        val ctx = msg.opt("public_context") as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
                        if (ctx.has("authorized_accounts") && !ctx.isNull("authorized_accounts")) {
                            val auths = ctx.opt("authorized_accounts") as? JSONArray ?: throw WatchParseException(ERR_BAD_REPLY)
                            if (auths.length() > MAX_AUTH_ACCOUNTS) throw WatchParseException(ERR_BAD_REPLY)
                            for (j in 0 until auths.length()) {
                                val a = requireSafeString(auths.opt(j), 64)
                                if (a == watchedAddress) signedByWatched = true
                            }
                        }
                    }
                    out += ActivityItem(
                        hash = hash,
                        label = programLabel(programId, profile, tokenProgram),
                        programId = programId,
                        feePayer = feePayer,
                        signedByWatched = signedByWatched,
                        isPrivate = false,
                    )
                } else {
                    val priv = item.opt("Private") as? JSONObject ?: throw WatchParseException(ERR_BAD_REPLY)
                    val hash = requireSafeString(priv.opt("hash"), 128)
                    out += ActivityItem(
                        hash = hash,
                        label = "Private transaction",
                        programId = null,
                        feePayer = null,
                        signedByWatched = false,
                        isPrivate = true,
                    )
                }
            }
            return out
        }

        private fun requireSafeString(value: Any?, maxLen: Int): String {
            val s = (value as? String)?.trim() ?: throw WatchParseException(ERR_BAD_REPLY)
            if (s.isEmpty() || s.length > maxLen || LnsUrl.hasControlOrBidi(s)) {
                throw WatchParseException(ERR_BAD_REPLY)
            }
            return s
        }

        private fun BorshReader.u128(): BigInteger = decodeUnsignedLittleEndian(take(16))
        private fun BorshReader.accountId(): String = LnsCrypto.base58Encode(take(32))
    }
}

/** Plain user-facing strings and shorteners for the Watch screen (JVM-testable). */
object WatchText {
    const val READER_OFF_LINE = "Turn on the LEZ reader on the Node screen first."

    /** Short account/program id: `72ct…1gp3`. */
    fun shortId(id: String): String = if (id.length <= 10) id else "${id.take(4)}…${id.takeLast(4)}"

    /** Short transaction hash: `a1b2c3…9f0e`. */
    fun shortHash(hash: String): String = if (hash.length <= 14) hash else "${hash.take(6)}…${hash.takeLast(4)}"

    /** Nonce line: `"Used 5 times"`. */
    fun nonceLine(nonce: Long): String =
        "Used ${NodeScreenText.number(nonce)} ${if (nonce == 1L) "time" else "times"}"

    /** Quiet line under the result card. */
    fun sourceLine(lezBlock: Long?): String = if (lezBlock != null) {
        "From this phone's LEZ reader, up to LEZ block ${NodeScreenText.number(lezBlock)}. Nothing was sent anywhere."
    } else {
        "From this phone's LEZ reader. Nothing was sent anywhere."
    }

    /** Notice shown alongside results while the local reader is still catching up; null when caught up. */
    fun catchingUpLine(indexerState: String?, lezBlock: Long?): String? {
        if (indexerState != "Syncing" && indexerState != "Starting") return null
        return if (lezBlock != null) {
            "The reader is still catching up (LEZ block ${NodeScreenText.number(lezBlock)}), so this may be behind."
        } else {
            "The reader is still catching up, so this may be behind."
        }
    }

    /** Compact heights line combining the local indexer block and the node's Logos height. */
    fun heightsLine(lezBlock: Long?, logosHeight: Long?): String? {
        val parts = mutableListOf<String>()
        if (lezBlock != null) parts += "LEZ block ${NodeScreenText.number(lezBlock)} on this phone"
        if (logosHeight != null) parts += "Logos block ${NodeScreenText.number(logosHeight)}"
        return if (parts.isEmpty()) null else parts.joinToString(" · ")
    }
}

/**
 * Pure list storage for the last 10 Watch lookups kept on this phone only (`SharedPreferences("watch")`,
 * never included in wallet backups).
 */
object WatchHistory {
    const val PREFS_NAME = "watch"
    const val KEY_RECENT = "recent"
    const val MAX_ITEMS = WatchReader.MAX_HISTORY

    fun parse(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(minOf(arr.length(), MAX_ITEMS))
            for (i in 0 until arr.length()) {
                if (out.size >= MAX_ITEMS) break
                val s = (arr.opt(i) as? String)?.trim() ?: continue
                if (s.isEmpty() || s.length > 64 || LnsUrl.hasControlOrBidi(s)) continue
                if (s !in out) out += s
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(current: List<String>, entry: String): List<String> {
        val clean = entry.trim()
        if (clean.isEmpty() || clean.length > 64 || LnsUrl.hasControlOrBidi(clean)) return current.take(MAX_ITEMS)
        val out = ArrayList<String>(MAX_ITEMS)
        out += clean
        for (item in current) {
            if (out.size >= MAX_ITEMS) break
            if (item != clean) out += item
        }
        return out
    }

    fun remove(current: List<String>, entry: String): List<String> =
        current.filter { it != entry }

    fun serialize(items: List<String>): String {
        val arr = JSONArray()
        for (item in items.take(MAX_ITEMS)) arr.put(item)
        return arr.toString()
    }
}

/** Saved lookups (bookmarks): names or addresses kept on this phone only, newest first, at most [MAX_ITEMS]. */
object WatchBookmarks {
    const val KEY_SAVED = "saved"
    const val MAX_ITEMS = 50

    private fun clean(entry: String): String? {
        val c = entry.trim()
        if (c.isEmpty() || c.length > 64 || LnsUrl.hasControlOrBidi(c)) return null
        return c
    }

    fun parse(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(minOf(arr.length(), MAX_ITEMS))
            for (i in 0 until arr.length()) {
                if (out.size >= MAX_ITEMS) break
                val c = clean(arr.opt(i) as? String ?: continue) ?: continue
                if (c !in out) out += c
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun contains(current: List<String>, entry: String): Boolean = clean(entry)?.let { it in current } ?: false

    /** Saves [entry] at the top, or removes it if it's already saved. Full list: unchanged. */
    fun toggle(current: List<String>, entry: String): List<String> {
        val c = clean(entry) ?: return current
        if (c in current) return current.filter { it != c }
        if (current.size >= MAX_ITEMS) return current
        return listOf(c) + current
    }

    fun remove(current: List<String>, entry: String): List<String> = current.filter { it != entry }

    fun serialize(items: List<String>): String {
        val arr = JSONArray()
        for (item in items.take(MAX_ITEMS)) arr.put(item)
        return arr.toString()
    }
}

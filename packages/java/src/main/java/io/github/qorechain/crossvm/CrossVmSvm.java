package io.github.qorechain.crossvm;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.ByteString;
import io.github.qorechain.query.ChainUpgrades;
import io.github.qorechain.query.ProtocolFeatures;
import io.github.qorechain.query.RestClient;
import io.github.qorechain.utils.Base58;
import io.github.qorechain.utils.Hex;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import qorechain.crossvm.v1.Tx.BridgeTargetPin;

/**
 * Cross-VM calls into SVM programs.
 *
 * <p>Two pieces:
 *
 * <ul>
 *   <li>The payload format of a call into an SVM program, used both by a native
 *       {@code MsgCrossVMCall} with target VM {@code "svm"} and, from chain v3.2.10, by
 *       an EVM contract or account calling the bridge precompile {@code 0x0901} with
 *       target VM 2:
 *       <pre>BE64(n) || n x [ address(32) || flags(1) ] || BE64(len(data)) || data</pre>
 *       with flags = 1 (signer) | 2 (writable). The chain refuses unknown flag bits,
 *       short or trailing bytes. Only the caller's own address may be a signer; the
 *       chain checks that, not this encoder.
 *   <li>The governance side of the chain v3.2.10 EVM bridge to the SVM: the bridge
 *       calls only programs on the crossvm allowlist ({@code svm:<program>}), each
 *       pinned to its code hash and last deploy slot unless the program may be listed
 *       unpinned. {@link #fetchBridgeSvmProgram} reads what a proposal needs and
 *       {@link #allowlistEntry} turns it into the allowlist entry and pin.
 * </ul>
 */
public final class CrossVmSvm {

    private CrossVmSvm() {}

    /** The bridge precompile's target VM number for the SVM ({@code executeCrossVMCall(2, program, payload)}). */
    public static final int BRIDGE_TARGET_VM_SVM = 2;

    /** The protocol switch that opens the EVM bridge to SVM programs (chain v3.2.10). */
    public static final String BRIDGE_SVM_FEATURE = "crossvm-bridge-svm";

    /**
     * Programs the SVM runtime runs natively (System, SPL Token, associated token,
     * Memo, address lookup tables). The bridge lists them unpinned only, and the
     * chain refuses them in strict CPI mode.
     */
    public static final List<String> BUILTIN_PROGRAMS = List.of(
            "11111111111111111111111111111111",
            "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA",
            "ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL",
            "MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr",
            "AddressLookupTab1e1111111111111111111111111");

    /** The REST route of the bridge program query; append the base58 program. */
    public static final String BRIDGE_SVM_PROGRAM_PATH = "/qorechain/crossvm/v1/bridge_svm_program/";

    // ---- payload codec ----

    /** One account an SVM instruction may touch. */
    public static final class AccountMeta {
        /** The 32 raw address bytes. */
        public final byte[] address;
        public final boolean isSigner;
        public final boolean isWritable;

        /** From the 32 raw address bytes. */
        public AccountMeta(byte[] address, boolean isSigner, boolean isWritable) {
            if (address == null || address.length != 32) {
                throw new IllegalArgumentException(
                        "an SVM address is 32 bytes, got " + (address == null ? 0 : address.length));
            }
            this.address = address.clone();
            this.isSigner = isSigner;
            this.isWritable = isWritable;
        }

        /** From a base58 address. */
        public AccountMeta(String base58, boolean isSigner, boolean isWritable) {
            this(decodeAddress(base58), isSigner, isWritable);
        }

        /** The address in base58. */
        public String base58() {
            return Base58.encode(address);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof AccountMeta m
                    && Arrays.equals(address, m.address)
                    && isSigner == m.isSigner
                    && isWritable == m.isWritable;
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(address) * 31 + (isSigner ? 1 : 0) + (isWritable ? 2 : 0);
        }

        @Override
        public String toString() {
            return "AccountMeta{" + base58() + ", signer=" + isSigner + ", writable=" + isWritable + "}";
        }
    }

    /** A decoded payload. */
    public static final class Instruction {
        public final List<AccountMeta> accounts;
        public final byte[] data;

        public Instruction(List<AccountMeta> accounts, byte[] data) {
            this.accounts = List.copyOf(accounts);
            this.data = data.clone();
        }
    }

    private static byte[] decodeAddress(String base58) {
        if (base58 == null) {
            throw new IllegalArgumentException("an SVM address is required");
        }
        byte[] b = Base58.decode(base58.trim());
        if (b.length != 32) {
            throw new IllegalArgumentException("an SVM address is 32 bytes, got " + b.length);
        }
        return b;
    }

    /**
     * Encode the payload of a cross-VM call into an SVM program (the chain's
     * {@code EncodeCrossVMInstruction}).
     */
    public static byte[] encodeInstruction(List<AccountMeta> accounts, byte[] data) {
        List<AccountMeta> as = accounts == null ? List.of() : accounts;
        byte[] d = data == null ? new byte[0] : data;
        ByteBuffer out = ByteBuffer.allocate(8 + as.size() * 33 + 8 + d.length);
        out.putLong(as.size());
        for (int i = 0; i < as.size(); i++) {
            AccountMeta m = as.get(i);
            if (m == null) {
                throw new IllegalArgumentException("accounts[" + i + "] is null");
            }
            out.put(m.address);
            out.put((byte) ((m.isSigner ? 1 : 0) | (m.isWritable ? 2 : 0)));
        }
        out.putLong(d.length);
        out.put(d);
        return out.array();
    }

    /** The same payload as {@code 0x} hex, for an EVM call. */
    public static String encodeInstructionHex(List<AccountMeta> accounts, byte[] data) {
        return Hex.encodePrefixed(encodeInstruction(accounts, data));
    }

    /** {@link #decodeInstruction(byte[])} of {@code 0x}-prefixed hex. */
    public static Instruction decodeInstruction(String hex) {
        if (hex == null || !hex.matches("^0x([0-9a-fA-F]{2})*$")) {
            throw new IllegalArgumentException("svm instruction payload must be 0x-prefixed hex");
        }
        return decodeInstruction(hex.length() == 2 ? new byte[0] : Hex.decode(hex));
    }

    /**
     * Decode a payload the way the chain does: every length checked against what
     * remains, unknown flag bits and trailing bytes refused.
     */
    public static Instruction decodeInstruction(byte[] p) {
        if (p == null || p.length < 8) {
            throw new IllegalArgumentException("payload too short for the account count");
        }
        ByteBuffer in = ByteBuffer.wrap(p);
        BigInteger n = new BigInteger(Long.toUnsignedString(in.getLong()));
        long most = (p.length - 8) / 33;
        if (n.compareTo(BigInteger.valueOf(most)) > 0) {
            throw new IllegalArgumentException(
                    "payload declares " + n + " accounts but carries at most " + most);
        }
        List<AccountMeta> accounts = new ArrayList<>();
        for (int i = 0; i < n.intValue(); i++) {
            byte[] addr = new byte[32];
            in.get(addr);
            int flags = in.get() & 0xff;
            if ((flags & ~3) != 0) {
                String bits = String.format("%8s", Integer.toBinaryString(flags)).replace(' ', '0');
                throw new IllegalArgumentException("account " + i + " has unknown flag bits set: " + bits);
            }
            accounts.add(new AccountMeta(addr, (flags & 1) != 0, (flags & 2) != 0));
        }
        if (in.remaining() < 8) {
            throw new IllegalArgumentException("payload too short for the data length");
        }
        String len = Long.toUnsignedString(in.getLong());
        if (!len.equals(Integer.toString(in.remaining()))) {
            throw new IllegalArgumentException(
                    "payload declares " + len + " data bytes but carries " + in.remaining());
        }
        byte[] data = new byte[in.remaining()];
        in.get(data);
        return new Instruction(accounts, data);
    }

    // ---- allowlist entries ----

    /** Whether {@code program} is the canonical base58 spelling of a 32-byte address. */
    public static boolean isCanonicalProgram(String program) {
        if (program == null || program.isEmpty()) {
            return false;
        }
        try {
            byte[] b = Base58.decode(program);
            return b.length == 32 && Base58.encode(b).equals(program);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The allowlist entry of an SVM program, {@code svm:<canonical base58>}. */
    public static String bridgeTarget(String program) {
        if (!isCanonicalProgram(program)) {
            throw new IllegalArgumentException(
                    "\"" + program + "\" is not the canonical base58 spelling of a 32-byte program address");
        }
        return "svm:" + program;
    }

    /** What {@code GET /qorechain/crossvm/v1/bridge_svm_program/{program}} answers (chain v3.2.10). */
    public static final class BridgeSvmProgram {
        public final boolean found;
        /** A built-in program (System, SPL Token, ATA, Memo): listed unpinned only. */
        public final boolean builtin;
        /** Base58; empty when the program is immutable. */
        public final String upgradeAuthority;
        /** SHA-256 of the program's runnable code, lower-case hex. */
        public final String codeHash;
        /** The program's last deploy slot (unsigned 64-bit). */
        public final BigInteger deploySlot;
        /** Whether the program may be listed without a pin. */
        public final boolean unpinnedAllowed;
        /** The allowlist entry, {@code svm:<program>}. */
        public final String target;
        /** {@code builtin}, {@code solana} or {@code legacy}. A legacy-ABI program cannot be listed. */
        public final String abi;

        public BridgeSvmProgram(
                boolean found,
                boolean builtin,
                String upgradeAuthority,
                String codeHash,
                BigInteger deploySlot,
                boolean unpinnedAllowed,
                String target,
                String abi) {
            this.found = found;
            this.builtin = builtin;
            this.upgradeAuthority = upgradeAuthority == null ? "" : upgradeAuthority;
            this.codeHash = codeHash == null ? "" : codeHash.toLowerCase(Locale.ROOT);
            this.deploySlot = deploySlot == null ? BigInteger.ZERO : deploySlot;
            this.unpinnedAllowed = unpinnedAllowed;
            this.target = target == null ? "" : target;
            this.abi = abi == null ? "" : abi;
        }

        /** Parse the REST answer (snake_case or camelCase names). */
        public static BridgeSvmProgram of(JsonNode b) {
            if (b == null || !b.isObject()) {
                throw new IllegalArgumentException("bridge_svm_program: empty response");
            }
            JsonNode slot = field(b, "deploy_slot", "deploySlot");
            BigInteger deploySlot = BigInteger.ZERO;
            if (slot != null && !slot.isNull() && !slot.asText().trim().isEmpty()) {
                try {
                    deploySlot = new BigInteger(slot.asText().trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(
                            "bridge_svm_program: deploy_slot is not an integer: \"" + slot.asText() + "\"");
                }
            }
            return new BridgeSvmProgram(
                    isTrue(field(b, "found", "found")),
                    isTrue(field(b, "builtin", "builtin")),
                    text(field(b, "upgrade_authority", "upgradeAuthority")),
                    text(field(b, "code_hash", "codeHash")),
                    deploySlot,
                    isTrue(field(b, "unpinned_allowed", "unpinnedAllowed")),
                    text(field(b, "target", "target")),
                    text(field(b, "abi", "abi")));
        }

        private static JsonNode field(JsonNode b, String snake, String camel) {
            JsonNode v = b.get(snake);
            return v != null ? v : b.get(camel);
        }

        private static boolean isTrue(JsonNode v) {
            return v != null && v.isBoolean() && v.asBoolean();
        }

        private static String text(JsonNode v) {
            return v == null || v.isNull() ? "" : v.asText();
        }
    }

    /**
     * Read what a governance proposal needs to list {@code program} on the EVM bridge
     * (chain v3.2.10). A node answers an error for a large program whose code hash no
     * transaction has recorded yet; retry after one does.
     */
    public static BridgeSvmProgram fetchBridgeSvmProgram(RestClient rest, String program) {
        bridgeTarget(program);
        return BridgeSvmProgram.of(rest.get(BRIDGE_SVM_PROGRAM_PATH + program));
    }

    /** How {@link #allowlistEntry} decides on a pin. */
    public enum PinMode {
        /** Pin every program except a built-in. */
        AUTO,
        /** Always pin (refused for a built-in). */
        PINNED,
        /** Never pin (refused when the program may not be listed unpinned). */
        UNPINNED
    }

    /** An allowlist entry and, unless listed unpinned, its pin. */
    public static final class AllowlistEntry {
        /** The allowlist entry, {@code svm:<program>}. */
        public final String target;
        /** The pin ({@code code_id} and {@code history_len} 0); {@code null} when unpinned. */
        public final BridgeTargetPin pin;

        public AllowlistEntry(String target, BridgeTargetPin pin) {
            this.target = target;
            this.pin = pin;
        }
    }

    /** {@link #allowlistEntry(BridgeSvmProgram, PinMode)} with {@link PinMode#AUTO}. */
    public static AllowlistEntry allowlistEntry(BridgeSvmProgram info) {
        return allowlistEntry(info, PinMode.AUTO);
    }

    /**
     * Turn a {@link #fetchBridgeSvmProgram} answer into the allowlist entry and, unless
     * the program is listed unpinned, its pin. Refuses what the chain would refuse: a
     * program that does not exist, a legacy-ABI program, a pinned built-in, an unpinned
     * program that may not be listed unpinned.
     */
    public static AllowlistEntry allowlistEntry(BridgeSvmProgram info, PinMode mode) {
        if (info == null || !info.found) {
            throw new IllegalArgumentException("the address names no deployed or built-in SVM program");
        }
        if ("legacy".equals(info.abi)) {
            throw new IllegalArgumentException(info.target + ": a legacy-ABI program cannot be listed on the bridge");
        }
        PinMode m = mode == null ? PinMode.AUTO : mode;
        boolean pinned = m == PinMode.PINNED || (m == PinMode.AUTO && !info.builtin);
        if (!pinned) {
            if (!info.unpinnedAllowed) {
                throw new IllegalArgumentException(
                        info.target + ": may not be listed unpinned (upgradable by a key other than governance)");
            }
            return new AllowlistEntry(info.target, null);
        }
        if (info.builtin) {
            throw new IllegalArgumentException(info.target + ": a built-in program is listed unpinned only");
        }
        if (!info.codeHash.matches("^[0-9a-f]{64}$")) {
            throw new IllegalArgumentException(info.target + ": the query returned no 32-byte code hash");
        }
        long slot;
        try {
            slot = Long.parseUnsignedLong(info.deploySlot.toString());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(info.target + ": deploy slot out of range: " + info.deploySlot);
        }
        BridgeTargetPin pin = BridgeTargetPin.newBuilder()
                .setTarget(info.target)
                .setCodeId(0)
                .setHistoryLen(0)
                .setSvmCodeHash(ByteString.copyFrom(Hex.decode(info.codeHash)))
                .setSvmDeploySlot(slot)
                .build();
        return new AllowlistEntry(info.target, pin);
    }

    // ---- network state ----

    /**
     * Whether the network admits {@code svm:} bridge entries. The protocol switch
     * {@value #BRIDGE_SVM_FEATURE} is the real gate (a network may skip straight to a
     * later release); only when the node lists no answer for it does this fall back to
     * the exact upgrade plan {@link ChainUpgrades#V3_2_10}.
     *
     * @throws ProtocolFeatures.FeatureQueryException when the network cannot be asked.
     */
    public static boolean isBridgeSvmEnabled(RestClient rest) {
        ProtocolFeatures.Lookup l = ProtocolFeatures.lookup(rest, BRIDGE_SVM_FEATURE);
        switch (l.state) {
            case ENABLED:
                return true;
            case DISABLED:
                return false;
            case NOT_SERVED:
                return ChainUpgrades.isApplied(rest, ChainUpgrades.V3_2_10, rest.baseUrl());
            default:
                throw new ProtocolFeatures.FeatureQueryException(
                        "cannot ask " + rest.baseUrl() + " for its protocol feature \"" + BRIDGE_SVM_FEATURE
                                + "\" (" + l.reason() + "), so whether svm: bridge entries are admitted"
                                + " is unknown: retry",
                        l.error);
        }
    }

    /**
     * The entries taken off the bridge allowlist while in strict CPI mode
     * ({@code bridge_svm_strict_delisted}, chain v3.2.10) in a
     * {@code /qorechain/crossvm/v1/params} body. Not part of {@code MsgUpdateParams}.
     */
    public static List<String> strictDelisted(JsonNode paramsBody) {
        List<String> out = new ArrayList<>();
        if (paramsBody == null || !paramsBody.isObject()) {
            return out;
        }
        JsonNode v = paramsBody.get("bridge_svm_strict_delisted");
        if (v == null && paramsBody.has("params")) {
            v = paramsBody.get("params").get("bridge_svm_strict_delisted");
        }
        if (v != null && v.isArray()) {
            for (JsonNode e : v) {
                out.add(e.asText());
            }
        }
        return out;
    }

    /** {@link #strictDelisted(JsonNode)} read from the network. */
    public static List<String> fetchStrictDelisted(RestClient rest) {
        return strictDelisted(rest.get("/qorechain/crossvm/v1/params"));
    }
}

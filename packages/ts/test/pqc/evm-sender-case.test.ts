import { describe, it, expect } from "vitest";
import type { EncodeObject } from "@cosmjs/proto-signing";

import { openEvmWindowMsg, closeEvmWindowMsg } from "../../src/pqc/evm-window";
import { authorizeEvmDelegationMsg, clearEvmDelegationMsg } from "../../src/pqc/evm-delegation";
import { qorechainRegistry } from "../../src/messages/registry";
import { msg } from "../../src/index";

const LOWER = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
const UPPER = LOWER.toUpperCase();
const MIXED = "Qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
const registry = qorechainRegistry();

/** The protobuf Any bytes of a message, as they go into the signed body. */
function bytes(m: EncodeObject): Uint8Array {
  return registry.encodeAsAny(m).value;
}

const builders: Array<[string, (sender: string) => EncodeObject]> = [
  ["openEvmWindowMsg", (sender) => openEvmWindowMsg({ sender, blocks: 100, maxTxs: 2, maxValue: "1000", nativeOnly: true })],
  ["closeEvmWindowMsg", (sender) => closeEvmWindowMsg(sender)],
  [
    "authorizeEvmDelegationMsg",
    (sender) => authorizeEvmDelegationMsg({ sender, delegate: "0x0000000000000000000000000000000000000000", blocks: 10 }),
  ],
  ["clearEvmDelegationMsg", (sender) => clearEvmDelegationMsg(sender)],
];

describe("EVM window and consent builders: sender case", () => {
  for (const [name, build] of builders) {
    it(`${name}: an upper-case sender gives the same bytes as the lower-case one`, () => {
      const lower = build(LOWER);
      const upper = build(UPPER);
      expect((upper.value as { sender: string }).sender).toBe(LOWER);
      expect(bytes(upper)).toEqual(bytes(lower));
    });

    it(`${name}: a mixed-case sender is refused`, () => {
      expect(() => build(MIXED)).toThrow(/mixed case|upper and lower case/);
    });

    it(`${name}: a sender that is not a qor account address is refused`, () => {
      expect(() => build("qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5hv3hws")).toThrow();
    });
  }

  it("the msg.pqc composers lower-case an all-upper-case sender", () => {
    const pairs: Array<[EncodeObject, EncodeObject]> = [
      [msg.pqc.closeEvmWindow({ sender: UPPER }), msg.pqc.closeEvmWindow({ sender: LOWER })],
      [msg.pqc.clearEvmDelegation({ sender: UPPER }), msg.pqc.clearEvmDelegation({ sender: LOWER })],
      [
        msg.pqc.authorizeEvmDelegation({ sender: UPPER, delegate: "0x0000000000000000000000000000000000000000", blocks: 5n }),
        msg.pqc.authorizeEvmDelegation({ sender: LOWER, delegate: "0x0000000000000000000000000000000000000000", blocks: 5n }),
      ],
      [
        msg.pqc.openEvmWindow({ sender: UPPER, blocks: 5n, maxTxs: 1n, maxValue: "1", nativeOnly: true }),
        msg.pqc.openEvmWindow({ sender: LOWER, blocks: 5n, maxTxs: 1n, maxValue: "1", nativeOnly: true }),
      ],
    ];
    for (const [u, l] of pairs) expect(bytes(u)).toEqual(bytes(l));
  });
});

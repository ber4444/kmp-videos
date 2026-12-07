// Safari 27.2 mispasses f32/f64 values through JS tail calls into Wasm (WebKit bug 329421,
// JetBrains CMP-10986). Skiko wraps its Wasm exports in tail calls; Compose then lays out with NaN
// sizes and the app stays white. A call in a try block is not in tail position.
'use strict';

const TAIL_CALL_WRAPPER =
    /\(\.\.\.([\w$]+)\)\s*=>\s*\(\s*([\w$]+)\s*=\s*([\w$]+)\._(\.[\w$]+|\[("|')[\w$]+\5\])\s*\)\s*\(\s*\.\.\.\1\s*\)/g;

function rewriteTailCallWrappers(source) {
    let count = 0;
    const code = source.replace(TAIL_CALL_WRAPPER, (_match, rest, binding, holder, member) => {
        count++;
        return `(...${rest}) => { try { return (${binding} = ${holder}._${member})(...${rest}) } catch (e) { throw e } }`;
    });
    return { code, count };
}

function findTailCallWrappers(code) {
    return Array.from(code.matchAll(TAIL_CALL_WRAPPER), (match) => match[0]);
}

function skikoNoTailCallLoader(source) {
    const { code, count } = rewriteTailCallWrappers(source);
    if (count === 0) {
        throw new Error(`${this.resourcePath}: no skiko export wrapper matched; the Safari workaround was not applied`);
    }
    return code;
}

module.exports = skikoNoTailCallLoader;
module.exports.rewriteTailCallWrappers = rewriteTailCallWrappers;
module.exports.findTailCallWrappers = findTailCallWrappers;

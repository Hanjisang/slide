// Synthetic CSP layout follows TestParserReadsPyramidAndAssociatedImages.
const { writeFileSync } = require('node:fs')
const { crc32, deflateSync } = require('node:zlib')

function entry(uid, type, count, value) {
  const header = Buffer.alloc(22)
  header.writeUInt16LE(uid >>> 16)
  header.writeUInt16LE(uid & 0xffff, 2)
  header.writeUInt16LE(type, 4)
  header.writeBigUInt64LE(BigInt(count), 6)
  header.writeBigUInt64LE(BigInt(value.length), 14)
  return Buffer.concat([header, value])
}

const leaf = (uid, value) => entry(uid, 1, 1, value)
const sequence = (uid, ...children) => entry(uid, 14, children.length, Buffer.concat(children))
const u32 = value => { const bytes = Buffer.alloc(4); bytes.writeUInt32LE(value); return bytes }
const u64 = value => { const bytes = Buffer.alloc(8); bytes.writeBigUInt64LE(BigInt(value)); return bytes }
const f32 = value => { const bytes = Buffer.alloc(4); bytes.writeFloatLE(value); return bytes }

function pngChunk(type, data) {
  const content = Buffer.concat([Buffer.from(type), data])
  const length = Buffer.alloc(4)
  const checksum = Buffer.alloc(4)
  length.writeUInt32BE(data.length)
  checksum.writeUInt32BE(crc32(content))
  return Buffer.concat([length, content, checksum])
}
const pngHeader = Buffer.alloc(13)
pngHeader.writeUInt32BE(1)
pngHeader.writeUInt32BE(1, 4)
pngHeader[8] = 8
const pixel = Buffer.concat([Buffer.from('89504e470d0a1a0a', 'hex'), pngChunk('IHDR', pngHeader),
  pngChunk('IDAT', deflateSync(Buffer.from([0, 128]))), pngChunk('IEND', Buffer.alloc(0))])
const header = Buffer.alloc(128)
header.write('MEDIC')
header.writeUInt16LE(64, 12)
const thumb = sequence(0x20001, leaf(0x20002, Buffer.from([2])), leaf(0x20003, u32(1)),
  leaf(0x20004, u32(1)), leaf(0x20005, u64(0)), leaf(0x20006, u64(pixel.length)))
function frame(width, height, offset) {
  const tile = Buffer.alloc(36)
  tile.writeUInt32LE(Math.min(width, 256))
  tile.writeUInt32LE(Math.min(height, 256), 4)
  tile.writeBigUInt64LE(BigInt(offset), 8)
  tile.writeBigUInt64LE(BigInt(pixel.length), 16)
  return sequence(0x2001f, leaf(0x20022, u32(width)), leaf(0x20023, u32(height)),
    leaf(0x20021, f32(1)), sequence(0x20024, leaf(0x20025, tile)))
}
const config = sequence(0x40001, leaf(0x40007, u32(256)), leaf(0x40008, u32(256)),
  leaf(0x40009, f32(40)), leaf(0x4000a, f32(0.25)), leaf(0x60002, f32(2)))
const frames = sequence(0x2001e, frame(512, 256, pixel.length), frame(256, 128, 2 * pixel.length))
const scan = sequence(0x50001, sequence(0x50002, config, sequence(0x20009, sequence(0x2000a, frames))))
if (!process.argv[2]?.endsWith('.csp')) throw new Error('Specify an output .csp path')
writeFileSync(process.argv[2], Buffer.concat([header, thumb, leaf(0x30001, Buffer.concat([pixel, pixel, pixel])), scan]), {flag:'wx'})

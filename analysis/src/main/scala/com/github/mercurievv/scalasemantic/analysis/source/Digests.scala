package com.github.mercurievv.scalasemantic.analysis.source

import java.security.MessageDigest

/** Content digests of source files: the write guard's sha256 and the MD5 SemanticDB records. */
object Digests:

  /** Lowercase hex SHA-256 of `bytes` — a cheap concurrent-edit guard for `annotated_source` write
    * mode: a caller reads a file (getting back its `sha256`), edits it, and passes that hash back
    * as `baseHash`; a mismatch means the file changed on disk meanwhile.
    */
  def sha256Hex(bytes: Array[Byte]): String = hex("SHA-256", "%02x", bytes)

  /** Uppercase hex MD5, the digest SemanticDB itself stores in `TextDocument.md5` — matching its
    * algorithm and casing is the whole point, so this is not interchangeable with [[sha256Hex]].
    */
  def md5Hex(bytes: Array[Byte]): String = hex("MD5", "%02X", bytes)

  /** Has a file changed since the compile that produced its SemanticDB, given the MD5 the index
    * recorded for it (`recordedMd5`) and its `currentBytes`?
    *
    * `Some(true)` = the file on disk differs from the text the annotations were derived from;
    * `Some(false)` = they agree; `None` = the index carries no digest for this file, so the
    * question cannot be answered — reported as absence rather than as "current", which would be a
    * guess.
    */
  def staleAgainstIndex(recordedMd5: Option[String], currentBytes: Array[Byte]): Option[Boolean] =
    recordedMd5.map(recorded => !recorded.equalsIgnoreCase(md5Hex(currentBytes)))

  private def hex(algorithm: String, byteFormat: String, bytes: Array[Byte]): String =
    MessageDigest
      .getInstance(algorithm)
      .nn
      .digest(bytes)
      .nn
      .map(b => byteFormat.format(b & 0xff))
      .mkString

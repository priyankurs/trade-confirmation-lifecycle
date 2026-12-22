package posttrade.confirmation.fix

import cats.syntax.all.*

/** A parsed FIX tag=value message. Field order is preserved because repeating groups depend on it. */
final case class FixMessage(fields: Vector[(Int, String)]):
  def get(tag: Int): Option[String] = fields.collectFirst { case (t, v) if t == tag => v }

  def require(tag: Int): Either[FixError, String] =
    get(tag).filter(_.nonEmpty).toRight(FixError.MissingTag(tag, msgType))

  def msgType: String = get(Tags.MsgType).getOrElse("?")

enum FixError:
  case Malformed(reason: String)
  case BadBodyLength(declared: Int, actual: Int)
  case BadChecksum(declared: String, actual: String)
  case MissingTag(tag: Int, msgType: String)
  case InvalidValue(tag: Int, value: String)
  case Unsupported(description: String)

  def message: String = this match
    case FixError.Malformed(reason)              => s"Malformed FIX message: $reason"
    case FixError.BadBodyLength(declared, actual) => s"BodyLength(9) is $declared but body is $actual bytes"
    case FixError.BadChecksum(declared, actual)   => s"CheckSum(10) is $declared but computed $actual"
    case FixError.MissingTag(tag, msgType)        => s"Required tag $tag missing from MsgType=$msgType"
    case FixError.InvalidValue(tag, value)        => s"Invalid value '$value' for tag $tag"
    case FixError.Unsupported(description)        => s"Unsupported: $description"

/** Tag numbers used by this service (FIX 4.4 dictionary). */
object Tags:
  val Account          = 1
  val AvgPx            = 6
  val BeginString      = 8
  val BodyLength       = 9
  val CheckSum         = 10
  val Currency         = 15
  val ExecID           = 17
  val SecurityIDSource = 22
  val LastPx           = 31
  val LastQty          = 32
  val MsgSeqNum        = 34
  val MsgType          = 35
  val SenderCompID     = 49
  val SendingTime      = 52
  val Side             = 54
  val Symbol           = 55
  val TargetCompID     = 56
  val Text             = 58
  val TransactTime     = 60
  val SettlDate        = 64
  val TradeDate        = 75
  val AllocAccount     = 79
  val AllocQty         = 80
  val SecurityID       = 48
  val ExecType         = 150
  val GrossTradeAmt    = 381
  val ConfirmID        = 664
  val ConfirmStatus    = 665
  val ConfirmTransType = 666
  val ConfirmType      = 773
  val ConfirmRejReason = 774
  val AffirmStatus     = 940

/** Low-level FIX framing: parsing, validation of BodyLength(9) and CheckSum(10), and encoding.
  *
  * Accepts either SOH (0x01) or `|` as the field delimiter, so messages copied from logs can be pasted straight in.
  */
object FixCodec:

  val SOH: Char = '\u0001'

  def parse(raw: String): Either[FixError, FixMessage] =
    // strip() (unlike trim()) leaves the SOH control character alone
    val msg   = normalise(raw.strip())
    val parts = msg.split(SOH).toVector
    for
      fields <- parts.traverse(parseField)
      _      <- checkHeader(fields)
      _      <- checkBodyLength(msg, fields)
      _      <- checkChecksum(msg, fields)
    yield FixMessage(fields)

  /** Builds a complete message, computing BodyLength(9) and CheckSum(10). `body` must start with MsgType(35). */
  def encode(beginString: String, body: List[(Int, String)]): String =
    val bodyStr = body.map((tag, value) => s"$tag=$value$SOH").mkString
    val prefix  = s"${Tags.BeginString}=$beginString$SOH${Tags.BodyLength}=${bodyStr.length}$SOH"
    val unsigned = prefix + bodyStr
    unsigned + s"${Tags.CheckSum}=${checksum(unsigned)}$SOH"

  /** Sum of all bytes up to (not including) the CheckSum field, modulo 256, as three digits. */
  def checksum(s: String): String = f"${s.map(_.toInt).sum % 256}%03d"

  def pretty(msg: String): String = msg.replace(SOH, '|')

  private def normalise(s: String): String =
    if s.indexOf(SOH) >= 0 then s else s.replace('|', SOH)

  private def parseField(field: String): Either[FixError, (Int, String)] =
    field.indexOf('=') match
      case -1 => Left(FixError.Malformed(s"field '$field' has no '='"))
      case i =>
        field.substring(0, i).toIntOption match
          case Some(tag) => Right(tag -> field.substring(i + 1))
          case None      => Left(FixError.Malformed(s"tag '${field.substring(0, i)}' is not numeric"))

  private def checkHeader(fields: Vector[(Int, String)]): Either[FixError, Unit] =
    val leading = fields.take(3).map(_._1)
    if leading != Vector(Tags.BeginString, Tags.BodyLength, Tags.MsgType) then
      Left(FixError.Malformed("message must start with tags 8, 9, 35"))
    else if fields.lastOption.map(_._1) != Some(Tags.CheckSum) then
      Left(FixError.Malformed("message must end with tag 10"))
    else Right(())

  /** Body = everything after the BodyLength field up to and including the SOH before CheckSum. */
  private def checkBodyLength(msg: String, fields: Vector[(Int, String)]): Either[FixError, Unit] =
    val declared   = fields(1)._2
    val bodyStart  = s"${Tags.BeginString}=${fields(0)._2}$SOH${Tags.BodyLength}=$declared$SOH".length
    val trailerPos = trailerStart(msg)
    declared.toIntOption match
      case None                                      => Left(FixError.InvalidValue(Tags.BodyLength, declared))
      case Some(n) if n == trailerPos - bodyStart => Right(())
      case Some(n)                                   => Left(FixError.BadBodyLength(n, trailerPos - bodyStart))

  private def checkChecksum(msg: String, fields: Vector[(Int, String)]): Either[FixError, Unit] =
    val declared = fields.last._2
    val actual   = checksum(msg.substring(0, trailerStart(msg)))
    if declared == actual then Right(()) else Left(FixError.BadChecksum(declared, actual))

  private def trailerStart(msg: String): Int = msg.lastIndexOf(s"$SOH${Tags.CheckSum}=") + 1

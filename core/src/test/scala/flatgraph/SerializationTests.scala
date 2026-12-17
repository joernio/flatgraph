package flatgraph

import flatgraph.misc.DebugDump.debugDump
import flatgraph.storage.Deserialization.DeserializationException
import flatgraph.storage.Serialization.Counts
import flatgraph.storage.{Deserialization, Manifest, Serialization, WriterContext}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.file.{Files, Path, StandardOpenOption}
import java.io.{IOException, RandomAccessFile}
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.{CompletableFuture, ExecutionException, Executors}
import scala.util.Using

class SerializationTests extends AnyWordSpec with Matchers {

  "creates parent directories" in {
    val testRoot    = Files.createTempDirectory(getClass.getSimpleName)
    val storagePath = testRoot.resolve("non-existing-parent/graph.fg")

    val schema = TestSchema.make(1, 1)
    val graph  = new Graph(schema)

    val diff0 = new DiffGraphBuilder(schema)
    val V0_0  = new GenericDNode(0)
    val V0_1  = new GenericDNode(0)
    diff0
      ._addEdge(V0_0, V0_1, 0)
      ._addEdge(V0_1, V0_0, 0)
    DiffGraphApplier.applyDiff(graph, diff0)
    val originalDump = debugDump(graph)
    originalDump shouldBe
      """#Node numbers (kindId, nnodes) (0: 2), total 2
        |Node kind 0. (eid, nEdgesOut, nEdgesIn): (0, 2 [dense], 2 [dense]),
        |   V0_0   [0] -> V0_1
        |   V0_0   [0] <- V0_1
        |   V0_1   [0] -> V0_0
        |   V0_1   [0] <- V0_0
        |""".stripMargin

    val counts = Serialization.writeGraph(graph, storagePath)
    counts shouldBe Counts(nodeKinds = 1, edgeKinds = 2, propertyKinds = 0)

    val deserialized = Deserialization.readGraph(storagePath, Option(graph.schema))
    val newDump      = debugDump(deserialized)
    originalDump shouldBe newDump
  }

  /* Show that we're no longer vulnerable to the 'denial of service attack by manipulating the manifest'
   * issue filed here: https://github.com/joernio/flatgraph/security/advisories/GHSA-jqmx-3x2p-69vh
   * Note that we cannot prevent all potential 'small flatgraph file leads to OOM error' attacks.
   * Always treat untrusted files with precaution...
   */
  "is no longer vulnerable to manifest size attack" in {
    val schema = TestSchema.make(1, 0)
    val graph  = Graph(schema)
    val diff   = DiffGraphBuilder(schema).addNode(new GenericDNode(0))
    DiffGraphApplier.applyDiff(graph, diff)

    val storagePath = Files.createTempFile(s"flatgraph-${getClass.getSimpleName}", "fg")
    val counts      = Serialization.writeGraph(graph, storagePath)
    counts shouldBe Counts(nodeKinds = 1, edgeKinds = 0, propertyKinds = 0)
    patchFile(storagePath)

    // when the vulnerability was reported, the following line raised a:
    // `java.lang.OutOfMemoryError: Requested array size exceeds VM limit`
    intercept[DeserializationException] {
      Deserialization.readGraph(storagePath, Option(graph.schema))
    }.getMessage should include("corrupt file: manifest offset")
  }

  /* Show that a truncated file (manifest offset beyond EOF) produces a clear error instead of
   * `java.lang.IllegalArgumentException: capacity < 0` deep in ByteBuffer.allocate.
   */
  "rejects a truncated file where manifest offset points beyond EOF" in {
    val schema = TestSchema.make(1, 0)
    val graph  = Graph(schema)
    val diff   = DiffGraphBuilder(schema).addNode(new GenericDNode(0))
    DiffGraphApplier.applyDiff(graph, diff)

    val storagePath = Files.createTempFile(s"flatgraph-${getClass.getSimpleName}", "fg")
    Serialization.writeGraph(graph, storagePath)
    truncateFile(storagePath)

    intercept[DeserializationException] {
      Deserialization.readGraph(storagePath, Option(graph.schema))
    }.getMessage should include("corrupt file: manifest offset")
  }

  "rethrows a failed write that completed while the string queue was cleared" in {
    finishAfterFailedWrite(_.encodeAny(Array("alpha")))
  }

  "rethrows a failed write that completed while the compression queue was cleared" in {
    finishAfterFailedWrite(_ => ())
  }

  /** checks that finish reports an already failed write through an ExecutionException before writing the header or manifest */
  private def finishAfterFailedWrite(enqueue: WriterContext => Unit): Unit = {
    val path     = Files.createTempFile(getClass.getSimpleName, ".fg")
    val executor = Executors.newSingleThreadExecutor()
    Using.resource(FileChannel.open(path, StandardOpenOption.WRITE)) { channel =>
      val writer = new WriterContext(channel, executor)
      try {
        val failure = new IOException("injected write failure")
        writer.writeQueue.addOne(CompletableFuture.failedFuture[Any](failure))
        enqueue(writer)
        val manifest = new Manifest.GraphItem(Array.empty, Array.empty, Array.empty)
        intercept[ExecutionException](writer.finish(manifest)).getCause shouldBe failure
        channel.size() shouldBe 0
      } finally {
        executor.shutdown()
        writer.compressCtx.close()
      }
    }
  }

  /** manipulate file as detailed in https: //github.com/joernio/flatgraph/security/advisories/GHSA-jqmx-3x2p-69vh */
  private def patchFile(path: Path): Unit = {
    Using.resource(new RandomAccessFile(path.toFile, "rw")) { file =>
      // Seek to end and get file size
      file.seek(file.length())
      val fileSize = file.getFilePointer

      // Calculate malicious offset
      val maliciousOffset = fileSize - 2147483647L

      // Seek to position 8 and write the offset as little-endian long
      file.seek(8)
      val buffer = ByteBuffer.allocate(8)
      buffer.order(ByteOrder.LITTLE_ENDIAN)
      buffer.putLong(maliciousOffset)
      file.write(buffer.array())
    }
  }

  /** simulate a truncated file: keep only the header so the manifest offset always points past EOF */
  private def truncateFile(path: Path): Unit = {
    Using.resource(new RandomAccessFile(path.toFile, "rw")) { file =>
      file.setLength(storage.HeaderSize)
    }
  }

}

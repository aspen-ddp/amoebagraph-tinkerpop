package io.github.aspen_ddp.amoebagraph_tinkerpop.impl

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.TimeoutException

class ErrorTextSuite extends AnyFunSuite with Matchers:

  test("a multi-line message is joined into one line"):
    ErrorText.oneLine(new IllegalStateException("first\nsecond\r\nthird")) shouldBe "first second third"

  test("an error without a message is named by its class"):
    ErrorText.oneLine(new TimeoutException()) shouldBe "TimeoutException"

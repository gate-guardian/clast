// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.type;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class CTypeTest {
    @Test
    void parsesPointerLevelsAndQualifiers() {
        CType argv = CType.parse("const char *const *").orElseThrow();
        CType.Pointer outerPtr = assertInstanceOf(CType.Pointer.class, argv);
        assertFalse(outerPtr.qualifiers().isConst());
        CType.Pointer innerPtr = assertInstanceOf(CType.Pointer.class, outerPtr.pointee());
        assertTrue(innerPtr.qualifiers().isConst());
        CType.Base charBase = assertInstanceOf(CType.Base.class, innerPtr.pointee());
        assertEquals("char", charBase.rawName());
        assertTrue(charBase.qualifiers().isConst());
        assertEquals("const char *const *", argv.toCString());

        CType mutStructPtrConst = CType.parse("Pt *const volatile __restrict").orElseThrow();
        CType.Pointer pConst = assertInstanceOf(CType.Pointer.class, mutStructPtrConst);
        assertTrue(pConst.qualifiers().isConst());
        assertTrue(pConst.qualifiers().isVolatile());
        assertTrue(pConst.qualifiers().isRestrict());
        CType.Base ptBase = assertInstanceOf(CType.Base.class, pConst.pointee());
        assertEquals("Pt", ptBase.rawName());
        assertFalse(ptBase.qualifiers().isConst());
    }

    @Test
    void distinguishesPointerToArrayFromArrayOfPointersAndNestedArrays() {
        CType ptrToArr = CType.parse("int (*)[4]").orElseThrow();
        CType.Pointer p = assertInstanceOf(CType.Pointer.class, ptrToArr);
        CType.Array innerArr = assertInstanceOf(CType.Array.class, p.pointee());
        assertEquals(4L, innerArr.length());
        assertEquals(
                "int",
                assertInstanceOf(CType.Base.class, innerArr.elementType()).rawName());
        assertEquals("int (*)[4]", ptrToArr.toCString());

        CType arrOfPtr = CType.parse("const char *[4]").orElseThrow();
        CType.Array a = assertInstanceOf(CType.Array.class, arrOfPtr);
        assertEquals(4L, a.length());
        CType.Pointer elemPtr = assertInstanceOf(CType.Pointer.class, a.elementType());
        CType.Base elemBase = assertInstanceOf(CType.Base.class, elemPtr.pointee());
        assertEquals("char", elemBase.rawName());
        assertTrue(elemBase.qualifiers().isConst());

        CType matrix = CType.parse("int[3][4]").orElseThrow();
        CType.Array outerMatrix = assertInstanceOf(CType.Array.class, matrix);
        assertEquals(3L, outerMatrix.length());
        CType.Array innerMatrix = assertInstanceOf(CType.Array.class, outerMatrix.elementType());
        assertEquals(4L, innerMatrix.length());
        assertEquals(
                "int",
                assertInstanceOf(CType.Base.class, innerMatrix.elementType()).rawName());
        assertEquals("int [3][4]", matrix.toCString());

        CType unbounded = CType.parse("int[]").orElseThrow();
        assertNull(assertInstanceOf(CType.Array.class, unbounded).length());
    }

    @Test
    void parsesFunctionPointersAndFunctionsReturningFunctionPointers() {
        CType cbPtr = CType.parse("void *(*)(const char *, int (*)(void *))").orElseThrow();
        CType.Pointer outer = assertInstanceOf(CType.Pointer.class, cbPtr);
        CType.Function fn = assertInstanceOf(CType.Function.class, outer.pointee());
        CType.Pointer retPtr = assertInstanceOf(CType.Pointer.class, fn.returnType());
        assertEquals(
                "void", assertInstanceOf(CType.Base.class, retPtr.pointee()).rawName());
        assertEquals(2, fn.parameterTypes().size());
        assertInstanceOf(
                CType.Function.class,
                assertInstanceOf(CType.Pointer.class, fn.parameterTypes().get(1))
                        .pointee());
        assertEquals("void *(*)(const char *, int (*)(void *))", cbPtr.toCString());

        CType signalFn = CType.parse("void (*(int, void (*)(int)))(int)").orElseThrow();
        CType.Function outerFn = assertInstanceOf(CType.Function.class, signalFn);
        CType.Pointer returnedPtr = assertInstanceOf(CType.Pointer.class, outerFn.returnType());
        CType.Function returnedFn = assertInstanceOf(CType.Function.class, returnedPtr.pointee());
        assertEquals("void (*)(int)", returnedPtr.toCString());
        assertEquals(
                "void",
                assertInstanceOf(CType.Base.class, returnedFn.returnType()).rawName());
        assertEquals("void (*(int, void (*)(int)))(int)", signalFn.toCString());
    }

    @Test
    void parsesAnonymousTagsIgnoresClangExtensionsAndDelegatesFromCQualType() {
        CType anon = CType.parse("const struct (anonymous at /tmp/foo.h:12:5) * _Nullable")
                .orElseThrow();
        CType.Pointer ptr = assertInstanceOf(CType.Pointer.class, anon);
        CType.AnonymousTag tag = assertInstanceOf(CType.AnonymousTag.class, ptr.pointee());
        assertEquals(CType.TagKind.STRUCT, tag.tagKind());
        assertEquals("anonymous at /tmp/foo.h:12:5", tag.locationHint());
        assertTrue(tag.qualifiers().isConst());

        CType withNullability =
                CType.parse("int (*)(const char * _Nonnull, ...)").orElseThrow();
        CType.Function fn = assertInstanceOf(
                CType.Function.class,
                assertInstanceOf(CType.Pointer.class, withNullability).pointee());
        assertTrue(fn.variadic());
        assertEquals(1, fn.parameterTypes().size());

        QualType qualType = new QualType("MyInt", "int");
        assertEquals(
                "MyInt",
                assertInstanceOf(CType.Base.class, qualType.parse().orElseThrow())
                        .rawName());
        assertEquals(
                "int",
                assertInstanceOf(CType.Base.class, qualType.parseDesugared().orElseThrow())
                        .rawName());
        assertTrue(new QualType("void", null).parseDesugared().isEmpty());
    }

    @Test
    void distinguishesPrototypedVoidFromUnprototypedEmptyParameterList() {
        CType proto = CType.parse("int (void)").orElseThrow();
        CType unproto = CType.parse("int ()").orElseThrow();

        CType.Function protoFn = assertInstanceOf(CType.Function.class, proto);
        CType.Function unprotoFn = assertInstanceOf(CType.Function.class, unproto);

        assertTrue(protoFn.hasPrototype());
        assertFalse(unprotoFn.hasPrototype());
        assertTrue(protoFn.parameterTypes().isEmpty());
        assertTrue(unprotoFn.parameterTypes().isEmpty());
        assertNotEquals(protoFn, unprotoFn);
        assertEquals("int (void)", proto.toCString());
        assertEquals("int ()", unproto.toCString());

        CType protoPtr = CType.parse("void (*)(void)").orElseThrow();
        CType unprotoPtr = CType.parse("void (*)()").orElseThrow();
        assertEquals("void (*)(void)", protoPtr.toCString());
        assertEquals("void (*)()", unprotoPtr.toCString());

        CType.Base voidRet = new CType.Base(List.of("void"), TypeQualifiers.NONE);
        assertThrows(
                IllegalArgumentException.class,
                () -> new CType.Function(
                        voidRet, List.of(new CType.Base(List.of("int"), TypeQualifiers.NONE)), false, false));
        assertThrows(IllegalArgumentException.class, () -> new CType.Function(voidRet, List.of(), true, false));
        assertThrows(IllegalArgumentException.class, () -> new CType.Base(List.of(), TypeQualifiers.NONE));
        assertThrows(IllegalArgumentException.class, () -> new CType.Array(voidRet, -1L));
    }

    @Test
    void parsesAtomicParenthesizedTypesCallingConventionsAndRejectsDanglingAttribute() {
        CType atomicInt = CType.parse("_Atomic(int)").orElseThrow();
        CType.Base atomicBase = assertInstanceOf(CType.Base.class, atomicInt);
        assertEquals("int", atomicBase.rawName());
        assertTrue(atomicBase.qualifiers().isAtomic());
        assertEquals("_Atomic int", atomicInt.toCString());

        CType atomicPtr = CType.parse("_Atomic(int *)").orElseThrow();
        CType.Pointer p = assertInstanceOf(CType.Pointer.class, atomicPtr);
        assertTrue(p.qualifiers().isAtomic());
        assertEquals("int *_Atomic", atomicPtr.toCString());

        CType constAtomicPtr = CType.parse("const _Atomic(int) *").orElseThrow();
        CType.Pointer outerPtr = assertInstanceOf(CType.Pointer.class, constAtomicPtr);
        CType.Base pointee = assertInstanceOf(CType.Base.class, outerPtr.pointee());
        assertTrue(pointee.qualifiers().isConst());
        assertTrue(pointee.qualifiers().isAtomic());

        assertTrue(CType.parse("__attribute__((__vector_size__(4 * sizeof(int)))) int")
                .isEmpty());
        assertTrue(CType.parse("int (*)(void) __attribute__((ms_abi))").isEmpty());
        assertTrue(CType.parse("int (*__attribute__((cdecl)))(const char * _Nonnull, ...)")
                .isEmpty());
        assertTrue(CType.parse("int (__stdcall *)(int)").isEmpty());
        assertTrue(CType.parse("__declspec(dllexport) int").isEmpty());

        assertTrue(CType.parse("__attribute__ int").isEmpty());
        assertTrue(CType.parse("struct (anonymous at a.c:1:1) int").isEmpty());
        assertTrue(CType.parse("struct (anonymous at a.c:1:1) (anonymous at b.c:2:2)")
                .isEmpty());

        CType.Pointer anonConstPtr = assertInstanceOf(
                CType.Pointer.class,
                CType.parse("struct (anonymous at a.c:1:1) const *").orElseThrow());
        CType.AnonymousTag anonTag = assertInstanceOf(CType.AnonymousTag.class, anonConstPtr.pointee());
        assertTrue(anonTag.qualifiers().isConst());

        for (int mask = 0; mask < 16; mask++) {
            TypeQualifiers tq = TypeQualifiers.ofMask(mask);
            assertEquals(mask, tq.mask());
            assertSame(tq, TypeQualifiers.ofMask(mask));
        }

        String deepParens = "int " + "(".repeat(400) + "*" + ")".repeat(400);
        assertTrue(CType.parse(deepParens).isEmpty());
    }

    @Test
    void rejectsTypeofAndUnsupportedParenSpecifiersWithoutMisinterpretingAsFunctions() {
        List<String> unsupported = List.of(
                "typeof (n)",
                "typeof_unqual (n)",
                "__typeof (n)",
                "__typeof__ (n)",
                "const typeof (n) *",
                "int (*)(typeof (n))",
                "decltype(n)",
                "decltype(auto)",
                "_BitInt(128)",
                "_Alignas(int)");
        for (String spelling : unsupported) {
            assertTrue(CType.parse(spelling).isEmpty(), "Expected empty for unsupported specifier: " + spelling);
        }

        QualType typeofQual = new QualType("typeof (n)", "int");
        assertTrue(typeofQual.parse().isEmpty());
        assertEquals(
                "int",
                assertInstanceOf(CType.Base.class, typeofQual.parseDesugared().orElseThrow())
                        .rawName());

        CType typedefFn = CType.parse("MyInt (MyArg)").orElseThrow();
        CType.Function fn = assertInstanceOf(CType.Function.class, typedefFn);
        assertEquals(
                "MyInt", assertInstanceOf(CType.Base.class, fn.returnType()).rawName());
        assertEquals(1, fn.parameterTypes().size());
        assertEquals(
                "MyArg",
                assertInstanceOf(CType.Base.class, fn.parameterTypes().getFirst())
                        .rawName());
        assertEquals(
                "size_t (const char *)",
                CType.parse("size_t (const char *)").orElseThrow().toCString());
        assertTrue(CType.parse("MyRet (*)(MyArg)").isPresent());
    }

    @Test
    void enforcesUnifiedHeightBudgetAcrossFlatPointersArraysAndFunctionsWithoutBreakingWideSignatures() {
        assertTrue(CType.parse("int " + "*".repeat(12_000)).isEmpty());
        assertTrue(CType.parse("int " + "[1]".repeat(12_000)).isEmpty());
        assertTrue(CType.parse("int " + "()".repeat(400)).isEmpty());
        assertTrue(CType.parse("int (*" + "(".repeat(260) + "*" + ")".repeat(260) + ")[4]")
                .isEmpty());

        StringBuilder wideSig = new StringBuilder("void (");
        for (int i = 0; i < 300; i++) {
            if (i > 0) {
                wideSig.append(", ");
            }
            wideSig.append("int");
        }
        wideSig.append(")");
        CType.Function wideFn = assertInstanceOf(
                CType.Function.class, CType.parse(wideSig.toString()).orElseThrow());
        assertEquals(300, wideFn.parameterTypes().size());
        assertEquals(wideSig.toString(), wideFn.toCString());
    }
}

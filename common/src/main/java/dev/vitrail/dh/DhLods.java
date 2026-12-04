package dev.vitrail.dh;

import dev.vitrail.render.DistantDraw;
import dev.vitrail.render.DistantMesh;
import dev.vitrail.render.timing.PassTimings;
import dev.vitrail.Vitrail;

import com.mojang.blaze3d.GpuDeviceLossException;
import com.mojang.blaze3d.buffers.GpuBuffer;

import java.lang.classfile.ClassFile;
import java.lang.classfile.TypeKind;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Distant Horizons' own LOD geometry, taken where that mod hands it to its renderer.
 * <p>
 * <strong>Why the published road is not taken.</strong> The three interfaces a mod is meant to
 * substitute a shader through, {@code IDhApiShaderProgram},
 * {@code IDhApiGenericObjectShaderProgram} and {@code IDhApiFramebuffer}, are the ones Iris takes
 * ({@code compat/dh/DHCompatInternal.java:67-99}), and every one of them speaks in OpenGL names: a
 * program identifier, an attribute location, a framebuffer identifier. None of the three exists on
 * this backend, so what they publish is not a road that is hard to walk here, it is a road that
 * cannot be walked at all.
 * <p>
 * <strong>What is taken instead is one interface with one method.</strong> DH holds the pass that
 * draws its terrain behind {@code IDhTerrainRenderer}, bound into its own singleton injector by
 * {@code core/wrapperInterfaces/render/AbstractDhRenderApiDefinition.java:76} and read out of it
 * once by {@code core/render/renderer/LodRenderer.java:86}. That one method is handed the frame's
 * parameters and DH's own set of buffer containers, which is the whole of the far terrain: on the
 * Blaze backend each container holds ordinary blaze3d buffers, a {@code GpuBuffer} for its vertices
 * and another for its indices
 * ({@code common/render/blaze/wrappers/buffer/BlazeVertexBufferWrapper.java:42-51}), and the vertex
 * format DH built them with already carries the two attributes it added for Iris. Standing in that
 * one place reaches the geometry without reaching for anything DH draws it with.
 * <p>
 * <strong>From 3.4 on the interface is published, and it is no longer read out of a field.</strong>
 * {@code IDhApiTerrainRenderer} replaced the internal one, and {@code LodRenderer} asks the frame's
 * render definition for it on every pass ({@code RenderParam.renderDefinition.getTerrainRenderer()}),
 * the definition itself coming out of DH's override injector every frame. Blaze's definition answers
 * with a {@code static final}, so there is nothing left to write over: what is substituted instead is
 * the definition, through {@code DhApi.overrides}, which is the road DH publishes for it. The
 * definition is an abstract class, and a {@link Proxy} cannot stand in for one, so
 * {@link #defineDefinition} writes a subclass at runtime that hands every question to DH's own
 * definition but two: the terrain renderer, which is the proxy, and the vertex format, which is
 * the 16 byte one {@code render/DistantMesh} declares rather than Blaze's 24 byte one with the
 * texture offset on its end. The cost of standing there is a rebuild: DH holds each container to the
 * definition that built it ({@code LodBufferContainer.isIncompatibleWith}), so the far terrain is
 * rebuilt once when this engine takes it and once when it hands it back. The opaque half also
 * arrives in two passes there, {@code OPAQUE} and {@code OPAQUE_WITHOUT_SSAO}, and is taken whole
 * on the first and acknowledged on the second.
 * <p>
 * Everything is by name, for the reason {@link DhDepth} gives in full: DH is not a dependency this
 * can be built against, and tying the repository to one jar on one machine is worse than a
 * reflective road that stays quiet on a DH which cannot answer it. Nothing here throws into a frame.
 * Every failure resolves once, says so once, and leaves DH drawing its own far terrain for the rest
 * of the session, which is the picture this engine draws without this class.
 */
public final class DhLods {

	/** The interface with the one method, and the one thing this class stands in for, up to 3.3. */
	private static final String TERRAIN_RENDERER =
			"com.seibel.distanthorizons.core.wrapperInterfaces.render.renderPass.IDhTerrainRenderer";

	/** The same interface as DH publishes it from 3.4 on, which is how a 3.4 is told apart. */
	private static final String API_TERRAIN_RENDERER =
			"com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTerrainRenderer";

	/** What hands that renderer out from 3.4 on, and what this engine binds in DH's place. */
	private static final String RENDER_DEFINITION =
			"com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition";

	private static final String OVERRIDEABLE =
			"com.seibel.distanthorizons.api.interfaces.override.IDhApiOverrideable";

	private static final String API = "com.seibel.distanthorizons.api.DhApi";

	/**
	 * The format asked of DH from 3.4 on: the six elements {@code render/DistantMesh} declares, in 16
	 * bytes, which is the abstract definition's own default. Blaze's
	 * {@code POS_META_COLOR_MATERIAL_NORMAL_TEXTURE_OFFSET} writes the same 16 and eight more behind
	 * them, which {@link #checkStride} would turn away.
	 */
	private static final String VERTEX_FORMAT =
			"com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainVertexFormat";
	private static final String NARROW_FORMAT = "POS_META_COLOR_MATERIAL_NORMAL_TEXTURE";

	private static final String TERRAIN_CONTAINER = "com.seibel.distanthorizons.api.interfaces."
			+ "render.renderDef.objects.IDhApiTerrainBufferContainer";

	private static final String READ_ONLY_LIST =
			"com.seibel.distanthorizons.api.objects.util.IDhApiReadOnlyList";

	/** The renderer that reads that interface out of the injector, once, and keeps it in a field. */
	private static final String LOD_RENDERER =
			"com.seibel.distanthorizons.core.render.renderer.LodRenderer";

	private static final String BUFFER_CONTAINER = "com.seibel.distanthorizons.core.dataObjects."
			+ "render.bufferBuilding.LodBufferContainer";

	/**
	 * What the containers arrive in: a set of DH's own, which is no {@code Collection}.
	 * <p>
	 * Sorted in its name alone, so nothing here may read an order into it. Its {@code add} appends
	 * and never sorts, and the comparator it is built with is used by one constructor, the one
	 * taking a {@code Collection}, which is not the one DH calls
	 * ({@code core/util/objects/SortedArraySet.java:42-61} against
	 * {@code core/render/RenderBufferHandler.java:105}). What the walk below therefore reads is the
	 * order the quad tree's own {@code enabledSections} list holds, frustum culling aside.
	 */
	private static final String SORTED_SET =
			"com.seibel.distanthorizons.core.util.objects.SortedArraySet";

	private static final String BUFFER_WRAPPER = "com.seibel.distanthorizons.common.render.blaze."
			+ "wrappers.buffer.BlazeVertexBufferWrapper";

	/** Where DH publishes what is only there once it has started, its proxy and its config alike. */
	private static final String DELAYED = "com.seibel.distanthorizons.api.DhApi$Delayed";

	/** The two DH post passes this engine holds off, and the answer of a config not published yet. */
	private static final int SWITCHES = 2;
	private static final int UNREACHED = -1;

	/** What {@link #listed} holds when it holds nothing, shared so that forgetting costs nothing. */
	private static final Object[] NOTHING = new Object[0];

	private static boolean resolved;

	/**
	 * Volatile for the one reader off the render thread, {@code DistantProgram.warmAhead}: it
	 * asks whether the far terrain family's pipelines are worth compiling ahead, and a stale
	 * answer there costs a skipped or a wasted warm-up, never an image.
	 */
	private static volatile boolean usable;

	/**
	 * Whether DH's far terrain is currently taken out of it. False before {@link #install} first
	 * resolves, and dropped for good when DH stops cooperating mid-session: once it falls it
	 * never comes back up.
	 */
	public static boolean usable() {
		return usable;
	}

	/** The road to DH's own switch that moves its water half behind the deferred stage. */
	private static Field renderProxyField;
	private static Method deferTransparentMethod;

	/** Whether that switch has been thrown, which sticks until {@link #restore} lets go of it. */
	private static boolean deferred;

	/**
	 * Whether the two switches of DH's own post passes have been REACHED, which is what makes
	 * whatever took among them this engine's to hand back in {@link #restore}. Not whether both
	 * took: DH answers each one on its own, and one that refused is still one asked once and not
	 * every frame after.
	 */
	private static boolean muted;

	/** False once the road to those two has been walked and failed, which it will fail again. */
	private static boolean mutable = true;

	/**
	 * Whether DH's own clouds are held off for the pack being drawn, which is the one thing
	 * {@link #clouds} may hand back. Reached and not taken: a switch DH refused is still one asked
	 * once rather than every frame.
	 */
	private static boolean cloudsHeld;

	/** False once the road to DH's cloud switch has been walked and failed, or DH is not there. */
	private static boolean cloudsHoldable = true;

	/** The renderer DH bound for itself, which everything this engine does not serve falls back on. */
	private static Object original;

	/** What stands in its place, kept so that a frame can tell whether it is still standing. */
	private static Object substitute;

	/** Whether DH is a 3.4 or later, which decides which of the two roads below is walked. */
	private static boolean api;

	/** Up to 3.3: the renderer that keeps the interface in a field, and that field. */
	private static Object lodRenderer;
	private static Field rendererField;

	/**
	 * From 3.4: DH's override injector, the three of its members this walks, and the type the
	 * definition is bound under.
	 */
	private static Object overrides;
	private static Method overrideGet;
	private static Method overrideBind;
	private static Method overrideUnbind;
	private static Class<?> definitionType;

	/** The constructor of the definition {@link #defineDefinition} wrote, and what it is handed. */
	private static MethodHandle definitionMaker;
	private static Object narrowFormat;
	private static int priority;

	/** The definition bound in front of DH's own while this engine stands there. */
	private static Object definition;

	/**
	 * Whether the opaque half of this frame was drawn here, which is what the 3.4 pass that carries
	 * the rest of it ({@code OPAQUE_WITHOUT_SSAO}) is answered with: taken with it or handed to DH
	 * with it, never split between the two.
	 */
	private static boolean opaqueTaken;

	/**
	 * How long a 3.4 definition outlives the pack that bound it, which is what a pack reload is
	 * given to bind it again without DH rebuilding its far terrain twice in between.
	 */
	private static final long GRACE_NANOS = 10_000_000_000L;

	/**
	 * Whether the chain has released while the definition is still bound, and since when. Written
	 * and read on the render thread alone, by handBack, install and the proxy.
	 */
	private static boolean released;
	private static long releasedAt;

	/**
	 * The road from a container to its arrays, its corner and the corner's three coordinates. Handles
	 * of one shape whichever DH it is, fields up to 3.3 and the published getters from 3.4, so that
	 * the walk below reads one way. {@link #unshadedBuffers} is 3.4's third array, the opaque geometry
	 * DH keeps out of its ambient occlusion, and null before it.
	 */
	private static MethodHandle opaqueBuffers;
	private static MethodHandle translucentBuffers;
	private static MethodHandle unshadedBuffers;
	private static MethodHandle corner;
	private static MethodHandle cornerX;
	private static MethodHandle cornerY;
	private static MethodHandle cornerZ;

	private static Class<?> wrapperType;
	private static Field vertexBufferField;
	private static Method indexBufferMethod;
	private static Field indexCountField;
	private static Field vertexCountField;
	private static Field uploadedField;

	/** DH's own set is not a collection of the platform's, so it is walked by name. */
	private static Method setSize;

	/**
	 * The one member of that road asked for a section at a time, and a handle rather than a
	 * {@link Method} for it alone.
	 * <p>
	 * {@code Method.invoke} pays for the ask twice over every time it is made: an {@code Object[]}
	 * for its variable arity and an {@code Integer} for an index it has no way to pass as an
	 * {@code int}. {@code invokeExact} against a handle of DH's own signature passes the bare int
	 * and builds neither. What it does NOT buy is the call: a handle the compiler can fold is a
	 * {@code static final} one, this is settled into a field on the first pass because the class
	 * behind it need not exist at all, and DH's method is therefore reached through the handle
	 * rather than inlined into the walk. That is where {@code invoke} left it too, so this is two
	 * objects a section a half removed and nothing else moved.
	 */
	private static MethodHandle setGet;

	/** Said once a session, of the first pass that came through here carrying anything. */
	private static boolean reported;

	/** Whether DH's own stride has been measured against the format declared over it. */
	private static boolean strideChecked;

	/**
	 * DH's containers as its last listing held them, and the two halves read out of that listing.
	 * <p>
	 * <strong>The listing is what moves, and a container in it does not.</strong> DH clears and
	 * refills ONE set out of the sections its quad tree says are enabled and its frustum did not
	 * cull ({@code core/render/RenderBufferHandler} in {@code buildRenderList}, reached from
	 * {@code core/render/renderer/LodRenderer.renderTerrain} under its {@code firstPass} alone and
	 * never from the deferred half), so the set is the same object every frame and only what is in
	 * it says whether anything changed. What it is filled with is
	 * {@code LodRenderSection.renderBufferContainer}, and a section only ever holds a container
	 * whose buffers are already uploaded whole: the assignment takes the container or null on its
	 * {@code buffersUploaded}, which is set once the futures of all of its wrappers have completed,
	 * and a section whose data changed gets a NEW container while the old one is closed. So a
	 * container that is in the listing carries the same buffers, the same counts and the same corner
	 * for as long as it is in it, and the containers alone answer whether the reading below is still
	 * the right one.
	 * <p>
	 * <strong>What that refill is not is once every frame DH draws, and the one frame it misses is
	 * where a kept answer can carry a closed buffer.</strong>
	 * {@code core/api/internal/ClientApi.renderLodLayer} is entered twice a frame and can return
	 * from the first entry while the second still draws: the recovery from a renderer disabled by an
	 * exception clears its own flag and returns before {@code LodRenderer.render}, and a
	 * {@code DhApiBeforeRenderEvent} that cancels returns there too while the deferred half answers
	 * to an event of its own. On such a frame the set is the one the last drawing frame left, and
	 * {@code runRenderThreadTasks} has already run at the head of it, that being where a container
	 * replaced since really frees its buffers ({@code LodBufferContainer.close} queueing the work
	 * rather than doing it). Nothing moved, so the answer kept for that half is handed back with
	 * buffers closed under it. What makes that safe is not this class: {@code render/DistantDraw}
	 * asks {@code isClosed} of both buffers of every piece on both halves
	 * ({@code render/DistantDraw.java:712} and {@code :875}) and drops the piece, so the memo rests
	 * on that guard and is not to be read as a promise the buffers are live.
	 * <p>
	 * Compared rather than hashed: a hash of a listing this wide would trade a stale far terrain for
	 * a handful of instructions, and the walk that compares is the walk that would hash.
	 * <p>
	 * Worked out here rather than asked of DH because there is nothing to ask: 3.2.1 puts no
	 * generation on the set, on the handler that fills it or on the frame's own parameters.
	 */
	private static Object[] listed = NOTHING;

	private static int listedCount;

	private static List<Section> opaqueSections;
	private static List<Section> translucentSections;

	/**
	 * How many times {@link #forget} has let go of all three, which is read across a
	 * {@link #build} and nowhere else.
	 * <p>
	 * The walk that builds an answer can drop the very thing the answer would be kept beside:
	 * {@link #checkStride} closes the road from inside it and {@link #restore} forgets on its way
	 * out. An answer written after that would put a far view of containers, and the buffers under
	 * them, straight back into a class nothing will call again, and hold them for the session.
	 */
	private static int drops;

	/**
	 * Whether DH handed a pass over since the last {@link #install}, which is once a frame.
	 * <p>
	 * DH's renderer is a setting of its own and can be turned off mid-session, and it is turned off
	 * where nothing here can see it: {@code core/api/internal/ClientApi.renderLodLayer} returns on a
	 * {@code rendererMode} that is not DEFAULT, DISABLED first of all, before either half reaches
	 * {@code core/render/renderer/LodRenderer}, so this class is not called at all rather than
	 * called with an empty listing. What is kept would then be the containers of the last frame DH
	 * drew, and the buffers under them, held for as long as the pack is.
	 */
	private static boolean drawn;

	private DhLods() {
	}

	/**
	 * Puts this engine in DH's place for the far terrain, and keeps it there.
	 * <p>
	 * Called every frame rather than once, and the reason is DH's own lifecycle rather than caution:
	 * it reads the interface out of its injector on the first frame it renders and keeps what it
	 * read in a field of its own, so a substitution made before that frame would be read over
	 * without a word. What this costs once it has taken is one reflective read of a field.
	 */
	public static void install() {
		if (!resolved) {
			resolve();
		}

		if (!usable) {
			return;
		}

		// A pack is drawn again inside the grace handBack left the 3.4 definition, so the one still
		// bound is taken back as it stands and DH rebuilds nothing. The switches it handed back are
		// thrown again below, as they are on any first frame.
		released = false;

		// Nothing of DH's held across a frame DH did not draw, for the reason the drawn field
		// gives. This line stands between the two halves of a frame rather than after both, that
		// being where the game calls this engine back, so a DH that goes quiet is let go of on the
		// second frame after rather than the first; what it cannot do is hold on for the session.
		if (!drawn) {
			forget();
		}
		drawn = false;

		try {
			// Thrown BEFORE the substitution and required rather than best effort: without it DH
			// draws its water half inside its FIRST pass, at the head of the game's opaque chunk
			// group (core/render/renderer/LodRenderer.java:258-263 under a false
			// getDeferTransparentRendering), so the half this engine records for the far side of
			// the deferred stage would be recorded before that stage has run, and the depth taken
			// as dhDepthTex1 would already carry the water. Iris throws the same switch for the
			// same reason (compat/dh/LodRendererEvents.java:92). Null while DH is still starting,
			// and then nothing is substituted this frame either: the two go together or not at all.
			if (!deferred && !defer()) {
				return;
			}

			if (api ? !bindDefinition() : !swapRenderer()) {
				return;
			}

			// After the substitution and never instead of it: what it holds off is a cost, so a
			// road to it that cannot be walked leaves the far terrain served all the same. Says so
			// itself and throws nothing back here.
			mute();
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			usable = false;
			// Whatever did take is handed back with it, a definition bound in front of DH's above
			// all: left there, it would keep DH's far terrain in this engine's vertex for the session.
			restore();
			Vitrail.logger().warn("Distant Horizons' far terrain cannot be taken over, so that mod "
					+ "keeps drawing it with its own shader for the rest of this session", e);
		}
	}

	/**
	 * Up to 3.3: writes the proxy over the renderer DH keeps in its field.
	 *
	 * @return whether the proxy stands, false while DH has not bound its renderers yet
	 */
	private static boolean swapRenderer() throws ReflectiveOperationException {
		Object standing = rendererField.get(lodRenderer);
		if (standing != substitute) {
			// Null while DH has not bound its renderers yet, which is every frame before the
			// first one it draws. Keeping null would lose DH's own renderer for good, so the
			// substitution waits for something to fall back on.
			if (standing == null) {
				return false;
			}

			original = standing;
			rendererField.set(lodRenderer, substitute);
		}

		return true;
	}

	/**
	 * From 3.4: binds a definition in front of DH's own, the first time and never again while it
	 * stands. Asked of the injector every frame all the same, because that is what DH asks too: a
	 * definition that stopped being the one handed out is a far terrain this engine no longer sees.
	 *
	 * @return whether this engine's definition is the one DH draws with, false while DH has bound
	 *         none of its own yet
	 */
	private static boolean bindDefinition() throws ReflectiveOperationException {
		Object standing = overrideGet.invoke(overrides, definitionType);
		if (standing == definition && definition != null) {
			return true;
		}

		if (standing == null) {
			return false;
		}

		if (definition != null) {
			// Something outranked it after it was bound. Rebinding would only fight it, so the far
			// terrain goes back to DH and stays there, which is what install's catch says.
			throw new IllegalStateException("another render definition, " + standing.getClass().getName()
					+ ", now outranks this engine's in Distant Horizons' override injector");
		}

		// Whatever already holds this engine's priority is another mod's, and a bind would put it
		// out without a word; the far terrain is left to that one instead.
		Object holder = overrideGet.getDeclaringClass().getMethod("get", Class.class, int.class)
				.invoke(overrides, definitionType, priority);
		if (holder != null && holder != standing) {
			throw new IllegalStateException("override priority " + priority + " is already held by "
					+ holder.getClass().getName());
		}

		Object terrain = definitionType.getMethod("getTerrainRenderer").invoke(standing);
		if (terrain == null) {
			return false;
		}

		Object made;
		try {
			made = definitionMaker.invoke(standing, substitute, narrowFormat, priority);
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Throwable e) {
			throw new InvocationTargetException(e);
		}

		original = terrain;
		overrideBind.invoke(overrides, definitionType, made);
		definition = made;
		Vitrail.logger().info("Distant Horizons draws with this engine's render definition in front of "
				+ "its own, so it rebuilds its far terrain once in a {} byte vertex", DistantMesh.STRIDE);

		return true;
	}

	/**
	 * Throws DH's own switch that moves its water half behind the deferred stage, where this
	 * engine's model of the frame expects it.
	 * <p>
	 * The frame it lands on pays one artefact, and it is accepted rather than mended: DH's first
	 * pass of that frame already ran with the switch off, water included, and its deferred entry
	 * then reads the switch on and draws the water again, so the far water is blended twice for
	 * that one frame. It is the same class of cost as the takeover itself landing on the next
	 * frame, once per session, and mending it would mean holding the whole takeover for a frame
	 * boundary nothing else needs.
	 *
	 * @return whether the switch is thrown, false while DH has not published its proxy yet
	 */
	private static boolean defer() throws ReflectiveOperationException {
		Object proxy = renderProxyField.get(null);
		if (proxy == null) {
			return false;
		}

		deferTransparentMethod.invoke(proxy, true);
		deferred = true;
		Vitrail.logger().info("Distant Horizons defers its water half behind the deferred stage, "
				+ "which is where the pack's own dh_water pass stands");

		return true;
	}

	/**
	 * Holds off the two passes DH draws over its own image once the terrain is down, neither of
	 * which anything downstream of here reads.
	 * <p>
	 * DH's third one, the apply, is already harmless for the reason {@code render/DistantDraw}
	 * gives: nothing of this engine lands in DH's colour or depth, so its apply shader finds the
	 * depth image as it cleared it and discards the whole screen. Its ambient occlusion and its fog
	 * are not harmless, they are paid: three full screen passes over that same image between them,
	 * the occlusion taking a second one to blur and apply itself
	 * ({@code common/render/blaze/postProcessing/BlazeDhSsaoRenderer.java:113-117}), and both are on
	 * by default ({@code core/config/Config.java:127} and {@code :447}), so an install that changed
	 * nothing pays for three screens of work a frame that are thrown away one pass later. Iris
	 * holds off the same two, through the same published config, at
	 * {@code compat/dh/LodRendererEvents.java:274-275}, and clears them again at {@code :281-282}.
	 * <p>
	 * <strong>What the three cost is the passes and not their bodies, and only one of the three
	 * even reaches its body.</strong> The image they read is DH's depth as it cleared it, which is
	 * nought under a reversed Z: the occlusion's own shader tests that correctly and leaves every
	 * pixel at once, while its apply and the fog both ask whether the depth is under one, which is
	 * true of nought, so those two run their full body over a screen of sky. That second half is
	 * DH's reversed Z defect rather than a cost of this engine, and a DH that fixes it would make
	 * these three passes cheap rather than free. Held off either way: a pass that draws nothing
	 * still binds, clears and stores its attachments.
	 * <p>
	 * Set rather than written: the API keeps its own value beside the player's, and {@link #restore}
	 * hands it back, so a session that stops drawing a pack finds its DH menu as it left it. Quiet
	 * about a road it cannot walk beyond one line, this being a cost and not a picture.
	 */
	private static void mute() {
		if (muted || !mutable) {
			return;
		}

		try {
			int held = hold(Boolean.FALSE);
			if (held == UNREACHED) {
				return;
			}

			// Latched on having reached them rather than on their having taken, so that whichever
			// DID take is handed back later. A switch forced and then forgotten would leave a
			// player's own menu answering for this engine long after it stopped drawing.
			muted = true;
			if (held == SWITCHES) {
				Vitrail.logger().info("Distant Horizons holds off its own ambient occlusion and "
						+ "fog, both of which draw over an image this engine never reads");
			} else {
				Vitrail.logger().info("Distant Horizons lets {} of its {} post passes be held off "
						+ "through its API, so it keeps drawing the rest over an image this engine "
						+ "never reads", held, SWITCHES);
			}
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			// hold sets the two switches one after the other, so a throw between them has already
			// forced the first with muted still false, and nothing later would ever hand it back.
			// Clearing returns whatever DID take, and a second throw changes nothing.
			try {
				hold(null);
			} catch (ReflectiveOperationException | RuntimeException | LinkageError swallowed) {
				e.addSuppressed(swallowed);
			}

			mutable = false;
			Vitrail.logger().info("Distant Horizons keeps drawing its own ambient occlusion and fog "
					+ "over an image this engine never reads, which costs a frame and shows "
					+ "nothing: {}", e.toString());
		}
	}

	/**
	 * Sets both switches to one value, or hands both back to the player when it is null.
	 * <p>
	 * The road is resolved on the spot rather than kept in fields: it is walked twice for a pack
	 * rather than once a frame, and one method that both callers share is worth more here than the
	 * eight fields holding it would save.
	 * <p>
	 * A switch answers whether it took: DH refuses through this road any config its own menu keeps
	 * to itself, and it says so rather than throwing. Counted rather than assumed, so that the line
	 * this engine writes about the two says what really happened to them.
	 *
	 * @return how many of the two took, or {@link #UNREACHED} while DH has published no config yet
	 */
	private static int hold(Boolean value) throws ReflectiveOperationException {
		Field field = Class.forName(DELAYED).getField("configs");
		Object configs = field.get(null);
		if (configs == null) {
			return UNREACHED;
		}

		// Every step is asked of the type DECLARED at the step above it, which is an interface of
		// DH's published API, rather than of the object in hand: the classes behind them are its
		// own and need not be public for this to reach them.
		Method graphics = field.getType().getMethod("graphics");
		Object graphicsConfig = graphics.invoke(configs);

		Method ambientOcclusion = graphics.getReturnType().getMethod("ambientOcclusion");
		Method fog = graphics.getReturnType().getMethod("fog");

		// The fog switch is the one DH points at rather than the one Iris still uses: its drawMode
		// is deprecated in favour of this since API 4.0.0 and reaches the same config entry through
		// a converter (core/api/external/methods/config/client/DhApiFogConfig.java:58-62), which is
		// the entry LodRenderer reads the API's answer out of (render/renderer/LodRenderer.java:189).
		Method enabled = ambientOcclusion.getReturnType().getMethod("enabled");
		Method dhFog = fog.getReturnType().getMethod("enableDhFog");

		// Both are declared on the one config value interface, which is the type the setters are
		// asked of.
		Class<?> configValue = enabled.getReturnType();

		int held = 0;
		for (Object one : List.of(enabled.invoke(ambientOcclusion.invoke(graphicsConfig)),
				dhFog.invoke(fog.invoke(graphicsConfig)))) {
			if (set(configValue, one, value)) {
				held++;
			}
		}

		return held;
	}

	/**
	 * Sets one of DH's config values through its API, or hands it back to the player when the value
	 * is null, and answers whether it took.
	 * <p>
	 * <strong>Under this mod's name where DH takes one.</strong> Its config value has two setters:
	 * {@code setValue(value, caller)}, whose second word is what its menu shows beside a value it
	 * will not let the player move ("Currently controlled by"), and the older {@code setValue(value)},
	 * which DH marks deprecated, answers that same line with UNKNOWN and logs a warning addressed to
	 * the mod's author, once for each setting. A DH that only has the older one is still served
	 * through it.
	 */
	private static boolean set(Class<?> configValue, Object one, Boolean value)
			throws ReflectiveOperationException {
		if (value == null) {
			return Boolean.TRUE.equals(configValue.getMethod("clearValue").invoke(one));
		}

		Method named;
		try {
			named = configValue.getMethod("setValue", Object.class, String.class);
		} catch (NoSuchMethodException e) {
			return Boolean.TRUE.equals(
					configValue.getMethod("setValue", Object.class).invoke(one, value));
		}

		return Boolean.TRUE.equals(named.invoke(one, value, Vitrail.MOD_NAME));
	}

	/**
	 * Holds DH's own clouds off while the pack being drawn asks for that, and hands them back to the
	 * player once it does not. Called every frame a pack is drawn, with its answer, and with no once
	 * nothing is, which costs nothing while the answer stands.
	 * <p>
	 * <strong>Iris answers the same question and walks another road to it.</strong> It cancels the
	 * one generic object DH names {@code Clouds} in a {@code DhApiBeforeGenericObjectRenderEvent}
	 * handler ({@code compat/dh/LodRendererEvents.java:124-132}), on the answer
	 * {@code compat/dh/DHCompatInternal.java:290} gives. That handler is a subclass of an abstract
	 * class of DH's, which this engine cannot write while DH is reached by name alone, so the same
	 * object is held off through DH's published switch for it instead,
	 * {@code genericRendering().cloudRenderingEnabled()}, which is what that renderer reads. Set
	 * rather than written, as {@link #mute} sets its two, so the player's own menu is left as it was
	 * and is answered again the moment no pack asks.
	 * <p>
	 * What it costs where it does not take is DH's clouds drawn by DH over the pack's sky, with
	 * nothing of the pack's lighting or fog on them; under blindness, where the pack's own clouds go
	 * black, they were the one bright thing left in the sky.
	 *
	 * @param avoid whether the pack being drawn keeps DH's clouds out, {@code PackValues.avoidsDhClouds}
	 */
	public static void clouds(boolean avoid) {
		if (avoid == cloudsHeld || !cloudsHoldable) {
			return;
		}

		try {
			Boolean took = holdClouds(avoid ? Boolean.FALSE : null);
			if (took == null) {
				// DH has not published its config yet; asked again on the next frame.
				return;
			}

			cloudsHeld = avoid;
			if (avoid) {
				Vitrail.logger().info(took
						? "Distant Horizons holds off its own clouds, which the pack asks to keep out "
								+ "of its sky"
						: "Distant Horizons does not let its own clouds be held off through its API, so "
								+ "it keeps drawing them over a sky whose pack asked to keep them out");
			}
		} catch (ClassNotFoundException e) {
			// The ordinary case: DH is simply not installed.
			cloudsHoldable = false;
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			// The road is closed below and every later call returns at once, the hand-back at
			// release among them, so a switch still held would stay held for the session with the
			// player's own menu locked on it. It is handed back first, as mute hands its two back,
			// and a second throw changes nothing.
			try {
				holdClouds(null);
			} catch (ReflectiveOperationException | RuntimeException | LinkageError swallowed) {
				e.addSuppressed(swallowed);
			}

			cloudsHeld = false;
			cloudsHoldable = false;
			Vitrail.logger().info("Distant Horizons keeps drawing its own clouds whatever the pack asks, "
					+ "its cloud switch not being one this engine can reach: {}", e.toString());
		}
	}

	/**
	 * Sets DH's cloud switch to one value, or hands it back to the player when it is null, on the
	 * road {@link #hold} walks for its two.
	 *
	 * @return whether it took, or null while DH has published no config yet
	 */
	private static Boolean holdClouds(Boolean value) throws ReflectiveOperationException {
		Field field = Class.forName(DELAYED).getField("configs");
		Object configs = field.get(null);
		if (configs == null) {
			return null;
		}

		Method graphics = field.getType().getMethod("graphics");
		Method genericRendering = graphics.getReturnType().getMethod("genericRendering");
		Method cloudRendering = genericRendering.getReturnType().getMethod("cloudRenderingEnabled");
		Object one = cloudRendering.invoke(genericRendering.invoke(graphics.invoke(configs)));

		return set(cloudRendering.getReturnType(), one, value);
	}

	/**
	 * One section of the far terrain: the corner it stands at, in blocks of the world, and the
	 * buffers it is drawn from.
	 * <p>
	 * The corner is the whole reason a section is a thing out here rather than a detail of DH's: the
	 * vertices under it hold block coordinates INSIDE it, three unsigned shorts wide, so what places
	 * them is this and it changes between draws of one pass.
	 */
	public record Section(int x, int y, int z, List<Piece> pieces) {

		public Section {
			pieces = List.copyOf(pieces);
		}
	}

	/**
	 * One draw of one section, in blaze3d's own objects and nothing of DH's. What crosses out of this
	 * package is this record and not a wrapper of DH's, so that nothing downstream of it is
	 * reflective.
	 */
	public record Piece(GpuBuffer vertices, GpuBuffer indices, int indexCount) {
	}

	private static void resolve() {
		resolved = true;

		try {
			api = present(API_TERRAIN_RENDERER);
			Class<?> rendererType = Class.forName(api ? API_TERRAIN_RENDERER : TERRAIN_RENDERER);

			if (api) {
				resolveDefinition(rendererType);
			} else {
				Class<?> lodRendererType = Class.forName(LOD_RENDERER);
				lodRenderer = lodRendererType.getField("INSTANCE").get(null);
				rendererField = lodRendererType.getDeclaredField("terrainRenderer");
				rendererField.setAccessible(true);
			}

			// The switch is published API, so the road to it is short: the delayed holder and the
			// one setter on the proxy's interface.
			renderProxyField = Class.forName(DELAYED).getField("renderProxy");
			deferTransparentMethod = renderProxyField.getType()
					.getMethod("setDeferTransparentRendering", boolean.class);

			resolveGeometry();

			substitute = Proxy.newProxyInstance(DhLods.class.getClassLoader(),
					new Class<?>[] { rendererType }, new Handler());

			usable = true;
			// And the second half of that sentence, because standing in DH's place takes something
			// away as well: DH's own pass fires one DhApiBeforeBufferRenderEvent per buffer
			// (common/render/blaze/BlazeDhTerrainRenderer.java:313-323) and this substitute records
			// the draws itself, so the event stays quiet for a HALF the pack really draws. The
			// granularity is the half and not the frame: a half handed back to DH, no program for
			// it, a broken chain or empty sections (DistantDraw.draw answering false), goes through
			// DH's own renderer and fires the event as ever, and so does everything while install
			// has not landed, this line being logged before either of install's early returns.
			// Said rather than fired: what an outside consumer wants from it is DH's own draw
			// about to happen, and none is about to happen for a half the pack has taken.
			Vitrail.logger().info("Distant Horizons found, its far terrain will be read where that "
					+ "mod hands it to its own renderer; that mod's own per buffer render event "
					+ "stays quiet for a half a pack draws, and still fires for one handed back");
		} catch (ClassNotFoundException e) {
			usable = false;
			// DH not being installed is the ordinary case and not worth a line above debug. DH being
			// installed without a class named here is not: that is a DH this was not written for, and
			// a silent answer to it is a far terrain the pack never draws with nothing to say why.
			if (present(DELAYED)) {
				Vitrail.logger().warn("Distant Horizons is installed but has no {}, so its far "
						+ "terrain cannot be taken over and that mod keeps drawing it with its own "
						+ "shader; this version of Distant Horizons is not one this engine knows",
						e.getMessage());
			} else {
				Vitrail.logger().debug("Distant Horizons is not installed: {}", e.getMessage());
			}
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			usable = false;
			Vitrail.logger().info("Distant Horizons is installed but not in a shape its far terrain "
					+ "can be taken out of, so that mod keeps drawing it: {}", e.toString());
		}
	}

	/** Whether DH has a class by this name, asked without loading it any further than that. */
	private static boolean present(String name) {
		try {
			Class.forName(name, false, DhLods.class.getClassLoader());
			return true;
		} catch (ClassNotFoundException | LinkageError e) {
			return false;
		}
	}

	/**
	 * From 3.4: opens the road to DH's override injector and writes the definition that is bound
	 * through it. Nothing is bound here: DH has not bound its own definition yet this early, and the
	 * one written here wraps whichever it does bind.
	 */
	private static void resolveDefinition(Class<?> rendererType) throws ReflectiveOperationException {
		definitionType = Class.forName(RENDER_DEFINITION);
		Class<?> overrideable = Class.forName(OVERRIDEABLE);

		Field field = Class.forName(API).getField("overrides");
		overrides = field.get(null);
		if (overrides == null) {
			throw new IllegalStateException("DhApi.overrides is not set");
		}

		Class<?> injector = field.getType();
		overrideGet = injector.getMethod("get", Class.class);
		overrideBind = injector.getMethod("bind", Class.class, overrideable);
		overrideUnbind = injector.getMethod("unbind", Class.class, overrideable);
		priority = injector.getField("DEFAULT_NON_CORE_OVERRIDE_PRIORITY").getInt(null);

		Class<?> formatType = Class.forName(VERTEX_FORMAT);
		narrowFormat = formatType.getField(NARROW_FORMAT).get(null);
		Object width = formatType.getField("bytesPerVertex").get(narrowFormat);
		if (!Integer.valueOf(DistantMesh.STRIDE).equals(width)) {
			throw new IllegalStateException(NARROW_FORMAT + " is " + width + " bytes a vertex where "
					+ "this engine's format declares " + DistantMesh.STRIDE);
		}

		definitionMaker = defineDefinition(definitionType, rendererType, formatType);
	}

	/**
	 * Writes, at runtime, a subclass of DH's render definition that hands every question to the
	 * definition it is built around, except the three it answers itself: the terrain renderer, the
	 * vertex format and the override priority.
	 * <p>
	 * Written as bytes because there is no other way to subclass a class this cannot be compiled
	 * against: a {@link Proxy} only implements interfaces. Defined as a hidden class beside this one,
	 * in this class loader, which sees DH's the way every reflective read here does. Every method it
	 * hands on is the definition's own public one, so a DH that adds one is served by the same loop;
	 * what this refuses is an abstract one it cannot see, which would leave the subclass unfinished.
	 *
	 * @return the subclass's constructor, as {@code (definition, terrain, format, priority)}
	 */
	private static MethodHandle defineDefinition(Class<?> parentType, Class<?> terrainType,
			Class<?> formatType) throws ReflectiveOperationException {
		for (Class<?> one = parentType; one != null; one = one.getSuperclass()) {
			for (Method method : one.getDeclaredMethods()) {
				if (Modifier.isAbstract(method.getModifiers()) && !Modifier.isPublic(method.getModifiers())) {
					throw new IllegalStateException("the render definition declares an abstract "
							+ "method this engine cannot see: " + method);
				}
			}
		}

		DhLods.class.getModule().addReads(parentType.getModule());

		ClassDesc self = ClassDesc.of(DhLods.class.getPackageName(), "DhLodsDefinition");
		ClassDesc parent = describe(parentType);
		ClassDesc terrain = describe(terrainType);
		ClassDesc format = describe(formatType);
		int hidden = ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL;

		byte[] bytes = ClassFile.of().build(self, type -> {
			type.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SYNTHETIC);
			type.withSuperclass(parent);
			type.withField("delegate", parent, hidden);
			type.withField("terrain", terrain, hidden);
			type.withField("format", format, hidden);
			type.withField("priority", ConstantDescs.CD_int, hidden);

			type.withMethodBody(ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void,
					parent, terrain, format, ConstantDescs.CD_int), ClassFile.ACC_PUBLIC, code -> code
							.aload(0).invokespecial(parent, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
							.aload(0).aload(1).putfield(self, "delegate", parent)
							.aload(0).aload(2).putfield(self, "terrain", terrain)
							.aload(0).aload(3).putfield(self, "format", format)
							.aload(0).iload(4).putfield(self, "priority", ConstantDescs.CD_int)
							.return_());

			for (Method method : parentType.getMethods()) {
				int modifiers = method.getModifiers();
				if (method.getDeclaringClass() == Object.class || Modifier.isStatic(modifiers)
						|| Modifier.isFinal(modifiers)) {
					continue;
				}

				ClassDesc[] parameters = Arrays.stream(method.getParameterTypes()).map(DhLods::describe)
						.toArray(ClassDesc[]::new);
				MethodTypeDesc signature = MethodTypeDesc.of(describe(method.getReturnType()), parameters);
				String name = method.getName();

				type.withMethodBody(name, signature, ClassFile.ACC_PUBLIC, code -> {
					if (parameters.length == 0 && "getTerrainRenderer".equals(name)) {
						code.aload(0).getfield(self, "terrain", terrain).areturn();
					} else if (parameters.length == 0 && "getTerrainVertexFormat".equals(name)) {
						code.aload(0).getfield(self, "format", format).areturn();
					} else if (parameters.length == 0 && "getPriority".equals(name)) {
						code.aload(0).getfield(self, "priority", ConstantDescs.CD_int).ireturn();
					} else {
						code.aload(0).getfield(self, "delegate", parent);
						int slot = 1;
						for (Class<?> parameter : method.getParameterTypes()) {
							TypeKind kind = TypeKind.from(parameter);
							code.loadLocal(kind, slot);
							slot += kind.slotSize();
						}
						code.invokevirtual(parent, name, signature);
						code.return_(TypeKind.from(method.getReturnType()));
					}
				});
			}
		});

		MethodHandles.Lookup made = MethodHandles.lookup().defineHiddenClass(bytes, true);
		return made.findConstructor(made.lookupClass(),
				MethodType.methodType(void.class, parentType, terrainType, formatType, int.class));
	}

	private static ClassDesc describe(Class<?> type) {
		return type.describeConstable().orElseThrow(
				() -> new IllegalStateException(type + " has no nominal descriptor"));
	}

	/**
	 * Opens the road from one container down to the buffers under it. Every member of it is public in
	 * DH; what is not published is which wrapper the buffers arrive in, since that is the backend's
	 * answer, so the Blaze one is named here and a container holding anything else reads as nothing
	 * to draw.
	 */
	private static void resolveGeometry() throws ReflectiveOperationException {
		MethodHandles.Lookup lookup = MethodHandles.publicLookup();
		MethodType reader = MethodType.methodType(Object.class, Object.class);
		MethodType coordinate = MethodType.methodType(int.class, Object.class);

		if (api) {
			Class<?> container = Class.forName(TERRAIN_CONTAINER);
			opaqueBuffers = lookup.unreflect(container.getMethod("getVboOpaqueWrappers")).asType(reader);
			translucentBuffers = lookup.unreflect(container.getMethod("getVboTransparentWrappers"))
					.asType(reader);
			unshadedBuffers = lookup.unreflect(container.getMethod("getVboWithoutSsaoWrappers"))
					.asType(reader);

			Method cornerGetter = container.getMethod("getMinCornerBlockPos");
			corner = lookup.unreflect(cornerGetter).asType(reader);
			Class<?> vector = cornerGetter.getReturnType();
			cornerX = lookup.unreflectGetter(vector.getField("x")).asType(coordinate);
			cornerY = lookup.unreflectGetter(vector.getField("y")).asType(coordinate);
			cornerZ = lookup.unreflectGetter(vector.getField("z")).asType(coordinate);
		} else {
			Class<?> container = Class.forName(BUFFER_CONTAINER);
			opaqueBuffers = lookup.unreflectGetter(container.getField("vboOpaqueWrappers")).asType(reader);
			translucentBuffers = lookup.unreflectGetter(container.getField("vboTransparentWrappers"))
					.asType(reader);
			unshadedBuffers = null;

			Field cornerField = container.getField("minCornerBlockPos");
			corner = lookup.unreflectGetter(cornerField).asType(reader);
			cornerX = lookup.unreflect(cornerField.getType().getMethod("getX")).asType(coordinate);
			cornerY = lookup.unreflect(cornerField.getType().getMethod("getY")).asType(coordinate);
			cornerZ = lookup.unreflect(cornerField.getType().getMethod("getZ")).asType(coordinate);
		}

		// What the containers arrive in: DH's own set up to 3.3, and the read-only list it publishes
		// from 3.4, which that same set implements.
		Class<?> set = Class.forName(api ? READ_ONLY_LIST : SORTED_SET);
		setSize = set.getMethod("size");
		// Widened to the types the walk really holds, an Object and an int, so that invokeExact
		// there matches without a cast either side of it.
		setGet = MethodHandles.publicLookup().unreflect(set.getMethod("get", int.class))
				.asType(MethodType.methodType(Object.class, Object.class, int.class));

		Class<?> wrapper = Class.forName(BUFFER_WRAPPER);
		wrapperType = wrapper;
		vertexBufferField = wrapper.getField("vertexGpuBuffer");
		indexBufferMethod = wrapper.getMethod("getIndexGpuBuffer");
		indexCountField = wrapper.getField("indexCount");
		vertexCountField = wrapper.getField("vertexCount");
		uploadedField = wrapper.getField("uploaded");
	}

	/** Stands in DH's place, reads what the pass was handed, and hands the pass back to DH. */
	private static final class Handler implements InvocationHandler {

		@Override
		public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
			// Released by handBack and not taken again by a pack since: every pass goes to DH as it
			// is, and the definition is unbound once the grace has run out.
			if (released && System.nanoTime() - releasedAt > GRACE_NANOS) {
				restore();
				Vitrail.logger().info("No pack has drawn Distant Horizons' far terrain for {} s, so "
						+ "that mod has its own render definition back and rebuilds in its own vertex",
						GRACE_NANOS / 1_000_000_000L);
			}

			// Up to 3.3: (parameters, opaque, set, profiler). From 3.4: (parameters, pass, list).
			boolean pass = usable && !released && "render".equals(method.getName()) && args != null
					&& args.length == (api ? 3 : 4);
			Boolean opaque = null;
			if (pass && api) {
				switch (((Enum<?>) args[1]).name()) {
					case "OPAQUE" -> opaque = Boolean.TRUE;
					case "TRANSPARENT" -> opaque = Boolean.FALSE;
					case "OPAQUE_WITHOUT_SSAO" -> {
						// The rest of the opaque half, which the OPAQUE pass of this frame already read
						// and drew with its own: drawn twice it would be lit twice, and drawn by DH
						// beside the pack's it would be lit by both engines.
						if (opaqueTaken) {
							return null;
						}
					}
					default -> {
						// A pass this was not written for goes to DH as it is.
					}
				}
			} else if (pass) {
				opaque = (Boolean) args[1];
			}

			if (opaque != null) {
				try {
					List<Section> sections = sections(args[2], opaque);
					report(sections, opaque);
					// Drawn by the pack, or handed straight back to DH below. There is no third answer
					// and no half of one: a pass this engine records and then lets DH record again
					// would draw the far terrain twice, once lit by each engine.
					boolean drawn = DistantDraw.draw(opaque, sections);
					if (opaque) {
						opaqueTaken = drawn;
					}
					if (drawn) {
						return null;
					}
				} catch (GpuDeviceLossException e) {
					throw e;
				} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
					opaqueTaken = false;
					usable = false;
					// Handed back for good and not merely stopped: this proxy stands in front of DH's
					// own renderer, so a failure that left it standing would go on paying for a
					// reflective hop on every buffer of every frame for nothing.
					restore();
					Vitrail.logger().warn("Distant Horizons' far terrain cannot be read out of the "
							+ "pass it is drawn in, so that mod keeps drawing it with its own shader "
							+ "for the rest of this session", e);
				}
			}

			try {
				return method.invoke(original, args);
			} catch (InvocationTargetException e) {
				// Unwrapped, or the proxy hands DH's own failure back to DH wrapped in one of ours.
				throw e.getCause();
			}
		}
	}

	/**
	 * Hands DH its far terrain back because no pack is drawn any more: the renderer, and its own
	 * frame order with it. Called when the chain releases, and it has to be: {@link #install} runs
	 * only while a pack is drawn, so nothing else would ever put the deferred-water switch back,
	 * and a session whose shaders were turned off would keep DH on a frame order it only holds for
	 * a consumer, its far-clip fade among the things that order turns off. Iris keeps the same
	 * switch tied to a live condition rather than latched
	 * ({@code compat/dh/LodRendererEvents.java:92}). Quiet and idempotent: the ordinary caller is
	 * every pack unload, most of which never took the far terrain over at all.
	 * <p>
	 * DH's clouds go back to the player here too, and whether or not the far terrain was ever taken:
	 * the pack's word about them stood on its own.
	 * <p>
	 * <strong>From 3.4 the definition stays bound for {@link #GRACE_NANOS} after this.</strong>
	 * Unbinding it costs DH a rebuild of its whole far terrain, and binding it again costs another,
	 * and a pack reload, a settings change in the pack screen among them, releases the chain and
	 * builds it again a moment later. So the switches go back now and the definition goes back only
	 * once no pack has asked for it for that long, which the proxy checks on DH's own frames: DH
	 * keeps calling it, the definition being still bound, and it hands every pass in between
	 * straight to DH's own renderer.
	 */
	public static void handBack() {
		clouds(false);

		if (substitute != null && original != null) {
			if (api && definition != null) {
				releasedAt = System.nanoTime();
				released = true;
				handBackSwitches();
			} else {
				restore();
			}
		}
	}

	/**
	 * Hands DH its own renderer back, so that nothing of this engine stands in the way of a far
	 * terrain it has stopped being able to serve.
	 */
	private static void restore() {
		released = false;
		try {
			if (api) {
				// Unbound rather than overwritten: the injector hands DH's own definition back out
				// the moment this one is gone, and DH rebuilds its far terrain in its own vertex.
				if (definition != null) {
					overrideUnbind.invoke(overrides, definitionType, definition);
				}
			} else if (original != null) {
				rendererField.set(lodRenderer, original);
			}
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			// Nothing left to try: the field that was written once cannot be written back. Said at
			// debug alone, the line that brought us here having already told the reader what is lost.
			Vitrail.logger().debug("Distant Horizons' own far terrain renderer cannot be put back", e);
		}

		definition = null;
		opaqueTaken = false;

		handBackSwitches();
	}

	/**
	 * Hands back what this engine set on DH beside its renderer: the deferred-water switch, the two
	 * post passes and the reading of its listing. Shared by {@link #restore} and by the 3.4
	 * {@link #handBack}, which keeps the definition bound a while longer and nothing else.
	 */
	private static void handBackSwitches() {
		// And its own frame order with it, so a DH handed back draws exactly as it does where this
		// engine does not stand in the way. Iris clears the same switch when it stops overriding
		// (compat/dh/LodRendererEvents.java:92 setting it from a live condition).
		if (deferred) {
			deferred = false;
			try {
				Object proxy = renderProxyField.get(null);
				if (proxy != null) {
					deferTransparentMethod.invoke(proxy, false);
				}
			} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
				Vitrail.logger().debug("Distant Horizons' deferred water switch cannot be put back", e);
			}
		}

		// And its own two post passes, which are worth having again the moment their image is the
		// one on screen. Handed back to the PLAYER rather than set true: what the menu says is his,
		// and this engine only ever stood in front of it.
		if (muted) {
			try {
				// Cleared only where the clearing really ran: a throw leaves the debt standing,
				// and so does UNREACHED, so the next restore tries again rather than forgetting
				// that a switch of the player's is still overridden.
				if (hold(null) != UNREACHED) {
					muted = false;
				}
			} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
				Vitrail.logger().debug("Distant Horizons' own ambient occlusion and fog cannot be "
						+ "handed back", e);
			}
		}

		// And the reading of DH's listing, because DH is free to drop what is in it the moment it has
		// its own renderer back: a session that stops drawing a pack would otherwise hold a far
		// view's worth of containers, and the buffers under them, until it draws one again.
		forget();
	}

	/**
	 * Lets go of DH's last listing and of both answers read out of it.
	 * <p>
	 * Dropped rather than emptied, because one caller is {@link #restore} and one road to it runs
	 * through {@link #checkStride}, which closes the road in the middle of a walk of the listing:
	 * {@link #build} holds the array it walks, so a drop under it leaves that one reading whole, and
	 * {@link #drops} is what tells the caller above it not to keep the answer afterwards.
	 */
	private static void forget() {
		drops++;
		listed = NOTHING;
		listedCount = 0;
		opaqueSections = null;
		translucentSections = null;
	}

	/**
	 * One half of one pass, out of DH's objects and into this engine's, and only when DH's listing
	 * is not the one the last answer was read out of.
	 * <p>
	 * The two halves keep an answer each because they are not the same reading: one walks a
	 * container's opaque wrappers and the other its transparent ones, so a listing that did not move
	 * still owes two lists. The listing itself is asked once per half all the same, and a listing
	 * that moved drops both: DH refills its set in the frame's first half, so an answer kept for the
	 * second would otherwise outlive the set it came out of.
	 */
	private static List<Section> sections(Object set, boolean opaque)
			throws ReflectiveOperationException {
		drawn = true;

		int count = (Integer) setSize.invoke(set);
		boolean moved = moved(set, count);

		// Under the switch both halves are read again whether the listing moved or not, so that a
		// frame reading it and a frame reusing what it read come off ONE jar. What the switch cannot
		// put back is the comparison above, which is what records the listing: the two readings
		// therefore differ by the reading alone, and the comparison's own price, one member read a
		// section that allocates nothing against the dozen reads and the five objects the reading
		// costs, is on both sides.
		if (moved || PassTimings.keepRedoneWork()) {
			opaqueSections = null;
			translucentSections = null;
		}

		List<Section> kept = opaque ? opaqueSections : translucentSections;
		if (kept == null) {
			int dropped = drops;
			kept = build(count, opaque);

			// Kept only where the walk left the road as it found it, which is what the count is
			// there for: checkStride closes the road from inside build and forgets on its way out,
			// and this answer written over that would hold what the forgetting just let go of.
			if (drops == dropped) {
				if (opaque) {
					opaqueSections = kept;
				} else {
					translucentSections = kept;
				}
			}
		}

		return kept;
	}

	/**
	 * Whether DH's listing holds other containers than the kept answers were read out of, and
	 * records the ones it holds now either way.
	 * <p>
	 * Walked whole rather than left the moment a difference shows, and that is not tidiness: the
	 * record IS what {@link #build} reads, so a walk that stopped early would build one half out of
	 * this frame's listing and the rest out of the last one.
	 */
	private static boolean moved(Object set, int count) throws ReflectiveOperationException {
		boolean moved = count != listedCount;
		if (listed.length < count) {
			listed = new Object[count];
			moved = true;
		}

		try {
			for (int index = 0; index < count; index++) {
				Object one = setGet.invokeExact(set, index);
				if (listed[index] != one) {
					listed[index] = one;
					moved = true;
				}
			}
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Throwable e) {
			// A handle hands back whatever its target threw, which is anything at all, where every
			// caller up to the proxy is written around the three this class can meet. DH's own
			// member reader declares none of its own, so this is the road nothing walks.
			throw new InvocationTargetException(e);
		}

		if (moved) {
			// Nothing of DH's held past the listing that named it: a far view walked away from would
			// otherwise keep its containers, and the buffers under them, for the whole session.
			Arrays.fill(listed, count, listed.length, null);
			listedCount = count;
		}

		return moved;
	}

	/**
	 * One half of one listing, out of DH's objects and into this engine's.
	 * <p>
	 * Off the record {@link #moved} has just taken rather than out of DH a second time: it is the
	 * same listing walked one call earlier, and asking for it twice would put back half of what
	 * comparing it costs. Held here for the length of the walk, so that a {@link #checkStride} that
	 * closes the road part way through leaves this one reading whole.
	 */
	private static List<Section> build(int count, boolean opaque)
			throws ReflectiveOperationException {
		Object[] containers = listed;

		// Given the width DH just answered with rather than grown into it. A far view hands out
		// thousands of sections, and a list that starts at ten reaches that by allocating a longer
		// array and copying the old one into it a dozen times over.
		List<Section> sections = new ArrayList<>(count);

		// One list refilled section by section rather than one built per section: the record copies
		// what it is handed, so nothing downstream can be holding this one, and a far view hands out
		// thousands of sections.
		List<Piece> pieces = new ArrayList<>();

		try {
			for (int index = 0; index < count; index++) {
				Object one = containers[index];

				pieces.clear();
				// Cast through Object: invokeExact takes its return type from the cast written against
				// it, and the handles answer Object, not Object[].
				collect((Object[]) (Object) (opaque ? opaqueBuffers : translucentBuffers).invokeExact(one),
						pieces);
				// From 3.4 the opaque half is two arrays, the second being what DH keeps out of its own
				// ambient occlusion, which this engine does not draw anyway.
				if (opaque && unshadedBuffers != null) {
					collect((Object[]) (Object) unshadedBuffers.invokeExact(one), pieces);
				}

				if (!pieces.isEmpty()) {
					Object at = (Object) corner.invokeExact(one);
					// Handed the working list, not a copy of it: the record's own constructor copies,
					// so copying here made the same array twice.
					sections.add(new Section((int) cornerX.invokeExact(at), (int) cornerY.invokeExact(at),
							(int) cornerZ.invokeExact(at), pieces));
				}
			}
		} catch (ReflectiveOperationException | RuntimeException | Error e) {
			throw e;
		} catch (Throwable e) {
			// The road nothing walks, for the reason moved gives.
			throw new InvocationTargetException(e);
		}

		// Counted where it is really built, which is what makes the count worth reading: a frame that
		// reused an answer adds nothing here, so a still camera on a settled far view reads nought.
		PassTimings.censusFarSections(sections.size());

		// Handed over as it stands rather than copied. The copy was one more array as wide as the far
		// view, twice a frame, and it bought nothing: this list is built here and is not the reused
		// one above it. What holds it afterwards reads it and never writes it, which is what lets the
		// same list answer several frames: {@code DistantDraw} keeps it for the light's own stage at
		// the tail of the frame and puts a fresh one in its place.
		return sections;
	}

	/** Every uploaded buffer of one of a container's arrays that holds anything, onto pieces. */
	private static void collect(Object[] wrappers, List<Piece> pieces)
			throws ReflectiveOperationException {
		if (wrappers == null) {
			return;
		}

		for (Object wrapper : wrappers) {
			// Anything but the Blaze wrapper is another backend's, and reads as nothing to draw.
			if (wrapper == null || !wrapperType.isInstance(wrapper)
					|| !uploadedField.getBoolean(wrapper)) {
				continue;
			}

			// Asked once and kept: the read below it is reflective like every other here, and it
			// answered the same number twice for every buffer of every section of every frame so
			// that one check could have it on the one frame a session where it looks.
			int written = vertexCountField.getInt(wrapper);
			if (written <= 0) {
				continue;
			}

			Object vertices = vertexBufferField.get(wrapper);
			Object indices = indexBufferMethod.invoke(wrapper);
			if (vertices instanceof GpuBuffer vertexBuffer
					&& indices instanceof GpuBuffer indexBuffer
					&& !vertexBuffer.isClosed()) {
				checkStride(vertexBuffer, written);
				pieces.add(new Piece(vertexBuffer, indexBuffer, indexCountField.getInt(wrapper)));
			}
		}
	}

	/** Says once what the far terrain really holds, which is what tells a reader it is reachable. */
	private static void report(List<Section> sections, boolean opaque) {
		if (reported || sections.isEmpty()) {
			return;
		}

		reported = true;
		int pieces = sections.stream().mapToInt(one -> one.pieces().size()).sum();
		int indices = sections.stream().flatMap(one -> one.pieces().stream())
				.mapToInt(Piece::indexCount).sum();
		Vitrail.logger().info("Distant Horizons' far terrain is reachable on this backend: {} "
				+ "sections, {} buffers, {} indices in the {} half", sections.size(), pieces, indices,
				opaque ? "opaque" : "translucent");
	}

	/**
	 * Checks that DH really wrote its vertices as wide as the format this engine declares over them,
	 * once a session, and closes the road when it did not.
	 * <p>
	 * <strong>A buffer's length divided by the vertices DH says are in it IS the stride, and the
	 * division holds because DH leaves no slack for it to fall over.</strong> One call sets both:
	 * {@code uploadVertexBuffer} keeps the count it is handed and allocates exactly the bytes the
	 * builder left in front of it, {@code position} to {@code limit}
	 * ({@code common/render/blaze/wrappers/buffer/BlazeVertexBufferWrapper.java:110} and
	 * {@code :133-136}). What the quotient has to be is DH's own constant,
	 * {@code LodQuadBuilder.BYTES_PER_VERTEX} at {@code :57}, and the six vertex elements
	 * {@code putVertex} writes add up to it ({@code LodQuadBuilder.java:479-518}). So a DH that added an
	 * element or widened one shows up here as another number; read through the wrong format, the
	 * same buffer draws a far terrain out of the wrong bytes, which is a picture rather than a
	 * failure. The road is closed rather than corrected: what a wider vertex means cannot be worked
	 * out from its width.
	 */
	private static void checkStride(GpuBuffer vertices, int count) {
		if (strideChecked || count <= 0) {
			return;
		}

		strideChecked = true;
		long stride = vertices.size() / count;
		if (stride != DistantMesh.STRIDE) {
			usable = false;
			restore();
			Vitrail.logger().warn("Distant Horizons writes {} bytes a vertex where this engine's "
					+ "format declares {}, so that mod keeps drawing its far terrain with its own "
					+ "shader for the rest of this session: read through the wrong format, its "
					+ "buffers would draw a landscape out of the wrong bytes", stride,
					DistantMesh.STRIDE);
		}
	}
}

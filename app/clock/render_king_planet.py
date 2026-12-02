"""Adapt the supplied planet in Blender and render a seamless 15-second standby loop."""
import bpy
from mathutils import Matrix, Vector
import math
from pathlib import Path
import sys

scene = bpy.context.scene
output = Path(sys.argv[sys.argv.index("--") + 1]).resolve()
output.mkdir(exist_ok=True, parents=True)
root = bpy.data.objects["Planet_Turntable_Root"]
house = bpy.data.objects["King_Kai_House"]
car = bpy.data.objects["King_Kai_Bel_Air_Car"]
radius = 3.20
tilt = math.radians(24)
normal = Vector((0, -math.sin(tilt), math.cos(tilt)))
u = Vector((1, 0, 0))
v = normal.cross(u)
frames = 360


def principled(material):
    nodes = material.node_tree.nodes
    shader = next((node for node in nodes if node.type == "BSDF_PRINCIPLED"), None)
    if shader is None:
        shader = nodes.new("ShaderNodeBsdfPrincipled")
        out = next((node for node in nodes if node.type == "OUTPUT_MATERIAL"), None)
        if out is None:
            out = nodes.new("ShaderNodeOutputMaterial")
        material.node_tree.links.new(shader.outputs["BSDF"], out.inputs["Surface"])
    return shader


def matte(name, color, roughness=.78):
    material = bpy.data.materials.new(name)
    material.diffuse_color = (*color, 1)
    material.use_nodes = True
    shader = principled(material)
    shader.inputs["Base Color"].default_value = (*color, 1)
    shader.inputs["Roughness"].default_value = roughness
    return material


def hide(obj):
    obj.hide_render = True
    obj.hide_viewport = True


for obj in bpy.data.objects:
    if obj.name.startswith(("Planet_Grass_Tufts", "Road_Center_Dashes")):
        hide(obj)
distant_road = bpy.data.objects.get("Snake_Way_End")
if distant_road is not None:
    bpy.data.objects.remove(distant_road, do_unlink=True)
grass = bpy.data.materials["Mat_Planet_Grass"]
shader = principled(grass)
for kind in ("Base Color", "Normal"):
    for link in list(shader.inputs[kind].links):
        grass.node_tree.links.remove(link)
shader.inputs["Base Color"].default_value = (.10, .35, .031, 1)
shader.inputs["Roughness"].default_value = .89
road = bpy.data.objects["Planet_Road_Asphalt"]
pavers = matte("White stone pavers", (.91, .88, .81))
nodes = pavers.node_tree.nodes
links = pavers.node_tree.links
tex = nodes.new("ShaderNodeTexCoord")
bricks = nodes.new("ShaderNodeTexBrick")
for key, value in {
    "Color1": (.96, .94, .88, 1), "Color2": (.73, .77, .78, 1),
    "Mortar": (.33, .32, .30, 1), "Scale": 1,
    "Brick Width": .143, "Row Height": .114, "Mortar Size": .007, "Mortar Smooth": .003,
}.items():
    bricks.inputs[key].default_value = value
links.new(tex.outputs["UV"], bricks.inputs["Vector"])
links.new(bricks.outputs["Color"], principled(pavers).inputs["Base Color"])
road.data.materials.clear()
road.data.materials.append(pavers)
uv = road.data.uv_layers.new(name="Road length and width") if not road.data.uv_layers else road.data.uv_layers.active
for face in road.data.polygons:
    angles = []
    positions = []
    for index in face.loop_indices:
        pos = road.data.vertices[road.data.loops[index].vertex_index].co.normalized()
        positions.append(pos)
        angles.append(math.atan2(pos.dot(v), pos.dot(u)) % math.tau)
    if max(angles) - min(angles) > math.pi:
        angles = [angle + math.tau if angle < math.pi else angle for angle in angles]
    for index, angle, pos in zip(face.loop_indices, angles, positions):
        uv.data[index].uv = (radius * angle, .34 + radius * math.asin(max(-1, min(1, pos.dot(normal)))))
curb = matte("Ivory curb", (.76, .75, .70))
for name in ("Planet_Road_Curb_N", "Planet_Road_Curb_S"):
    obj = bpy.data.objects[name]
    obj.data.materials.clear()
    obj.data.materials.append(curb)

# Rebuild the capsule as a continuous light-stone shell, with a low cap and an arched entrance.
for obj in list(house.children):
    hide(obj)
shell = matte("Cream limestone", (.76, .52, .29))
dark = matte("Dark window strips", (.055, .035, .031))
trim = matte("Warm ivory trim", (.93, .77, .49))
door = matte("Deep terracotta door", (.23, .088, .049))
cap = matte("Muted copper roof cap", (.48, .21, .10))
stone = matte("Entry stone", (.62, .58, .51))


def mesh(name, verts, faces, material, smooth=False):
    data = bpy.data.meshes.new(name)
    data.from_pydata(verts, [], faces)
    data.update()
    obj = bpy.data.objects.new(name, data)
    house.users_collection[0].objects.link(obj)
    obj.parent = house
    data.materials.append(material)
    for face in data.polygons:
        face.use_smooth = smooth
    return obj


def shell_mesh(name, profile, material, x=0, y=0):
    sides = 48
    vertices = [(x + r*math.cos(a*math.tau/sides), y + r*math.sin(a*math.tau/sides), z)
                for r, z in profile for a in range(sides)]
    faces = [(i*sides+j, i*sides+(j+1)%sides, (i+1)*sides+(j+1)%sides, (i+1)*sides+j)
             for i in range(len(profile)-1) for j in range(sides)]
    faces += [tuple(reversed(range(sides))), tuple(range(len(vertices)-sides, len(vertices)))]
    return mesh(name, vertices, faces, material, True)


def arch(name, center, y, z, half, wall, material):
    verts = [(center-half,y,z),(center+half,y,z)]
    verts += [(center+half*math.cos(a*math.pi/16),y,z+wall+half*math.sin(a*math.pi/16)) for a in range(17)]
    mesh(name, verts, [tuple(range(len(verts)))], material)


shell_mesh("Ivory capsule shell", [(.71,.035),(.78,.16),(.77,.32),(.70,.54),(.59,.72),(.46,.88),(.30,1.01),(.12,1.08),(.015,1.10)], shell)
shell_mesh("Copper antenna cap", [(.29,.94),(.27,1.02),(.20,1.09),(.13,1.12),(.018,1.12),(.012,1.48)], cap)
arch("Arched stone doorway",0,-.788,.08,.177,.21,trim)
arch("Terracotta entrance",0,-.794,.10,.133,.185,door)
shell_mesh("Raised entry step", [(.18,.035),(.18,.071)], stone, 0,-.83)
for start,end in ((-1.10,-.48),(-2.65,-2.03),(.34,.82),(2.30,2.84)):
    verts = [(r*math.cos(a),r*math.sin(a),z)
             for a in (start,start+(end-start)/3,start+2*(end-start)/3,end)
             for r,z in ((.773,.33),(.737,.46))]
    mesh("Slit window",verts,[(i,i+1,i+3,i+2) for i in (0,2,4)],dark)
shell_mesh("Low separate garage", [(.39,.04),(.42,.15),(.42,.28),(.35,.43),(.25,.53),(.015,.59)], shell,.98,.08)
arch("Garage pale arch",.98,-.352,.08,.27,.18,trim)
arch("Garage door",.98,-.359,.095,.21,.15,stone)

root.animation_data_clear()
car.animation_data_clear()
car.rotation_mode = "QUATERNION"
previous = None
for index in range(frames + 1):
    phase = index / frames
    angle = -1.14 + math.tau * 3 * phase
    direction = u*math.cos(angle) + v*math.sin(angle)
    forward = -u*math.sin(angle) + v*math.cos(angle)
    up = (direction*math.cos(.06/radius) + normal*math.sin(.06/radius)).normalized()
    side = forward.cross(up).normalized()
    q = Matrix((side, forward, up)).transposed().to_quaternion()
    if previous is not None and q.dot(previous) < 0:
        q.negate()
    previous = q.copy()
    root.rotation_euler.z = math.tau * phase
    car.location = up * (radius + .038)
    car.rotation_quaternion = q
    for obj, props in ((root,("rotation_euler",)),(car,("location","rotation_quaternion"))):
        for prop in props:
            obj.keyframe_insert(data_path=prop, frame=index+1)
scene.frame_start = 1
scene.frame_end = frames
scene.render.fps = 24
scene.camera = bpy.data.objects["Main_Camera"]
scene.camera.data.lens = 41
scene.cycles.device = "CPU"
scene.cycles.samples = 5
scene.cycles.max_bounces = 4
scene.cycles.use_denoising = True
scene.render.use_persistent_data = True
scene.render.resolution_x, scene.render.resolution_y = 432, 324
scene.render.resolution_percentage = 100
scene.render.threads_mode = "FIXED"
scene.render.threads = 8
scene.render.image_settings.file_format = "PNG"
scene.render.image_settings.color_mode = "RGBA"
scene.render.film_transparent = True
scene.frame_set(1)
bpy.ops.wm.save_as_mainfile(filepath=str(output.parent / "界王星-改版.blend"))
for i in range(1, frames + 1):
    file = output / f"{i:04}.png"
    if file.is_file():
        continue
    scene.frame_set(i)
    scene.render.filepath = str(file)
    bpy.ops.render.render(write_still=True)
    if i == 1 or i % 24 == 0:
        print(f"RENDER_PROGRESS {i}/{frames}", flush=True)
